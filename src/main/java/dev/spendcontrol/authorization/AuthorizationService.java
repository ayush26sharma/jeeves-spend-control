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
			return tx.execute(status -> decide(req));
		}
		catch (ResponseStatusException ex) { // the deliberate 409: a reused networkAuthId with different details
			throw ex;
		}
		catch (RuntimeException ex) { // caught outside the transaction: Postgres aborts a transaction after an error
			return answerFromStoredRow(req, ex);
		}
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

	/** Steps 1–7 in one transaction. */
	private SwipeResponse decide(SwipeRequest req) {
		String id = req.networkAuthId();
		Optional<StoredAuthorization> stored = authorizations.find(id);
		if (stored.isPresent()) {
			return replay(req, stored.get()); // a retry: the original answer, from the row just read
		}
		// Always the card row first, then the team row, so swipes can't deadlock each other.
		Optional<Card> found = cards.lockForSwipe(req.cardId());
		if (found.isEmpty()) {
			return SwipeResponse.declined(id, UNKNOWN_CARD); // answered, not stored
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
		return (reason != null) ? SwipeResponse.declined(id, reason) : SwipeResponse.approved(id);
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
	 * After a failure: if the swipe is stored after all (a duplicate that lost the race to its original, or a commit
	 * whose outcome was unknown), its stored decision, or 409 if the details differ. Otherwise an explicit DECLINED
	 * SYSTEM_ERROR, because a network that gets no answer may approve the swipe itself.
	 */
	private SwipeResponse answerFromStoredRow(SwipeRequest req, RuntimeException failure) {
		Optional<StoredAuthorization> stored;
		try {
			stored = authorizations.find(req.networkAuthId());
		}
		catch (RuntimeException lookupFailure) {
			failure.addSuppressed(lookupFailure);
			stored = Optional.empty();
		}
		if (stored.isPresent()) {
			log.info("Swipe {} failed but is stored; answering with the stored decision: {}", req.networkAuthId(),
					failure.toString());
			return replay(req, stored.get());
		}
		log.error("Swipe {} failed and nothing is stored; answering SYSTEM_ERROR", req.networkAuthId(), failure);
		return SwipeResponse.declined(req.networkAuthId(), SYSTEM_ERROR);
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
