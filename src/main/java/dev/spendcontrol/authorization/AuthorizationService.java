package dev.spendcontrol.authorization;

import static dev.spendcontrol.authorization.DeclineReason.BUDGET_EXCEEDED;
import static dev.spendcontrol.authorization.DeclineReason.CARD_FROZEN;
import static dev.spendcontrol.authorization.DeclineReason.CATEGORY_BLOCKED;
import static dev.spendcontrol.authorization.DeclineReason.OVER_TRANSACTION_LIMIT;
import static dev.spendcontrol.authorization.DeclineReason.SYSTEM_ERROR;
import static dev.spendcontrol.authorization.DeclineReason.UNKNOWN_CARD;

import java.util.Optional;

import dev.spendcontrol.budget.TeamRepository;
import dev.spendcontrol.card.Card;
import dev.spendcontrol.card.CardRepository;
import dev.spendcontrol.card.CardStatus;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Approves or declines swipes (spec §5 "Authorize a swipe"). */
@Service
public class AuthorizationService {

	private final TransactionTemplate tx;

	private final AuthorizationRepository authorizations;

	private final CardRepository cards;

	private final TeamRepository teams;

	public AuthorizationService(TransactionTemplate tx, AuthorizationRepository authorizations, CardRepository cards,
			TeamRepository teams) {
		this.tx = tx;
		this.authorizations = authorizations;
		this.cards = cards;
		this.teams = teams;
	}

	public SwipeResponse authorize(SwipeRequest req) {
		return tx.execute(status -> decide(req)).orElseGet(() -> answerFromStoredRow(req));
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
		if (reason == null && teams.reserve(card.teamId(), req.amountMinor()).isEmpty()) {
			reason = BUDGET_EXCEEDED;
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
		if (teams.blocksCategory(card.teamId(), req.mcc())) {
			return CATEGORY_BLOCKED;
		}
		if (req.amountMinor() > card.txnLimitMinor()) {
			return OVER_TRANSACTION_LIMIT;
		}
		return null;
	}

	/** For a replay: the stored decision, 409 if the details differ, or SYSTEM_ERROR if nothing is stored. */
	private SwipeResponse answerFromStoredRow(SwipeRequest req) {
		return authorizations.find(req.networkAuthId())
			.map(stored -> replay(req, stored))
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
