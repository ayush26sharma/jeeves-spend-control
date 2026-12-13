package dev.spendcontrol.authorization;

import static dev.spendcontrol.authorization.DeclineReason.BUDGET_EXCEEDED;
import static dev.spendcontrol.authorization.DeclineReason.CARD_FROZEN;
import static dev.spendcontrol.authorization.DeclineReason.CATEGORY_BLOCKED;
import static dev.spendcontrol.authorization.DeclineReason.OVER_TRANSACTION_LIMIT;
import static dev.spendcontrol.authorization.DeclineReason.SYSTEM_ERROR;
import static dev.spendcontrol.authorization.DeclineReason.UNKNOWN_CARD;
import static dev.spendcontrol.authorization.DeclineReason.VELOCITY_FREEZE;
import static dev.spendcontrol.authorization.DeclineReason.VELOCITY_LIMIT;

import java.util.Optional;

import dev.spendcontrol.alert.AlertOutbox;
import dev.spendcontrol.budget.TeamRepository;
import dev.spendcontrol.budget.TeamRepository.Reservation;
import dev.spendcontrol.card.Card;
import dev.spendcontrol.card.CardRepository;
import dev.spendcontrol.card.CardStatus;
import dev.spendcontrol.card.VelocityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Approves or declines swipes (spec §5 "Authorize a swipe"). */
@Service
public class AuthorizationService {

	private static final Logger log = LoggerFactory.getLogger(AuthorizationService.class);

	private final TransactionTemplate tx;

	private final AuthorizationRepository authorizations;

	private final CardRepository cards;

	private final TeamRepository teams;

	private final VelocityProperties velocity;

	private final AlertOutbox alerts;

	public AuthorizationService(TransactionTemplate tx, AuthorizationRepository authorizations, CardRepository cards,
			TeamRepository teams, VelocityProperties velocity, AlertOutbox alerts) {
		this.tx = tx;
		this.authorizations = authorizations;
		this.cards = cards;
		this.teams = teams;
		this.velocity = velocity;
		this.alerts = alerts;
	}

	/**
	 * Never throws except the deliberate 409. Anything that goes wrong rolls back, and the answer then comes from
	 * the stored row: a duplicate racing its original, a timeout, or a commit whose outcome is unknown.
	 */
	public SwipeResponse authorize(SwipeRequest req) {
		try {
			Optional<SwipeResponse> fresh = tx.execute(status -> decide(req));
			if (fresh.isPresent()) {
				return fresh.get();
			}
		}
		catch (RuntimeException ex) { // caught outside the transaction: Postgres aborts a transaction after an error
			log.warn("Swipe {} failed, answering from its stored row: {}", req.networkAuthId(), ex.toString());
		}
		return answerFromStoredRow(req);
	}

	/**
	 * Spec §5 "Reverse a swipe", keyed by the network's id. Safe to repeat: an already reversed swipe comes back
	 * unchanged. Unknown → 404; a decline holds no money → 409.
	 */
	public StoredAuthorization reverse(String networkAuthId) {
		return tx.execute(status -> {
			// Look first. Each statement sees what was committed before it started, so once the row is visible
			// here, the UPDATE below is sure to see it too, and a 200 always means REVERSED.
			StoredAuthorization row = authorizations.find(networkAuthId)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
			if (row.status() == AuthorizationStatus.DECLINED) {
				throw new ResponseStatusException(HttpStatus.CONFLICT, "a declined swipe holds no money to reverse");
			}
			authorizations.markReversed(networkAuthId)
				.ifPresent(reversal -> teams.release(reversal.teamId(), reversal.amountMinor()));
			return authorizations.find(networkAuthId).orElseThrow();
		});
	}

	/** Steps 1–7 in one transaction. Empty when this networkAuthId is already stored. */
	private Optional<SwipeResponse> decide(SwipeRequest req) {
		String id = req.networkAuthId();
		if (authorizations.find(id).isPresent()) {
			return Optional.empty();
		}
		Optional<Card> found = cards.lockForSwipe(req.cardId()); // the card row first, then the team row: no deadlocks
		if (found.isEmpty()) {
			return Optional.of(SwipeResponse.declined(id, UNKNOWN_CARD)); // answered, not stored
		}
		Card card = found.get();
		DeclineReason reason = brokenRule(card, req);
		if (reason == null) {
			Optional<Reservation> reserved = teams.reserve(card.teamId(), req.amountMinor());
			if (reserved.isPresent()) {
				alerts.raiseBudgetCrossings(card.teamId(), reserved.get().budgetMinor(),
						reserved.get().availableMinor(), req.amountMinor(), id);
			}
			else {
				reason = BUDGET_EXCEEDED;
			}
		}
		// Inserted last: a duplicate fails here and rolls back everything above, money included.
		authorizations.insert(req, card.teamId(),
				(reason != null) ? AuthorizationStatus.DECLINED : AuthorizationStatus.APPROVED, reason);
		return Optional.of((reason != null) ? SwipeResponse.declined(id, reason) : SwipeResponse.approved(id));
	}

	/** The first spend rule this swipe breaks, or null. */
	private DeclineReason brokenRule(Card card, SwipeRequest req) {
		if (card.status() == CardStatus.FROZEN) {
			return CARD_FROZEN;
		}
		// Card testing: count this attempt with the card's recent ones. Exact, because we hold the card's lock.
		int attempt = authorizations.attemptsInWindow(card.id(), velocity.window()) + 1;
		if (attempt >= velocity.freezeAt()) {
			cards.freeze(card.id());
			alerts.raiseCardFrozen(card.id(), card.teamId(), req.networkAuthId());
			return VELOCITY_FREEZE;
		}
		if (attempt > velocity.maxAttempts()) {
			return VELOCITY_LIMIT;
		}
		if (teams.blocksCategory(card.teamId(), req.mcc())) {
			return CATEGORY_BLOCKED;
		}
		if (req.amountMinor() > card.txnLimitMinor()) {
			return OVER_TRANSACTION_LIMIT;
		}
		return null;
	}

	/**
	 * The stored decision, 409 if the details differ, or an explicit DECLINED SYSTEM_ERROR when nothing is stored,
	 * because a network that gets no answer may approve the swipe itself.
	 */
	private SwipeResponse answerFromStoredRow(SwipeRequest req) {
		Optional<StoredAuthorization> stored;
		try {
			stored = authorizations.find(req.networkAuthId());
		}
		catch (RuntimeException ex) {
			log.error("Swipe {}: the lookup failed too, answering SYSTEM_ERROR", req.networkAuthId(), ex);
			stored = Optional.empty();
		}
		return stored.map(row -> replay(req, row))
			.orElseGet(() -> SwipeResponse.declined(req.networkAuthId(), SYSTEM_ERROR));
	}

	private static SwipeResponse replay(SwipeRequest req, StoredAuthorization stored) {
		boolean sameSwipe = stored.cardId() == req.cardId() && stored.amountMinor() == req.amountMinor()
				&& stored.mcc().equals(req.mcc());
		if (!sameSwipe) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "networkAuthId already used for a different swipe");
		}
		// The original answer: a hold reversed later was still APPROVED when the network asked.
		return (stored.status() == AuthorizationStatus.DECLINED)
				? SwipeResponse.declined(stored.networkAuthId(), stored.declineReason())
				: SwipeResponse.approved(stored.networkAuthId());
	}

}
