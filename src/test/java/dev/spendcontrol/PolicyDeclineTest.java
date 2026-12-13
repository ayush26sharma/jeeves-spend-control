package dev.spendcontrol;

import static dev.spendcontrol.authorization.DeclineReason.CARD_FROZEN;
import static dev.spendcontrol.authorization.DeclineReason.CATEGORY_BLOCKED;
import static dev.spendcontrol.authorization.DeclineReason.OVER_TRANSACTION_LIMIT;
import static dev.spendcontrol.authorization.DeclineReason.UNKNOWN_CARD;
import static org.assertj.core.api.Assertions.assertThat;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.DeclineReason;
import dev.spendcontrol.authorization.SwipeRequest;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Spec test 4: each spend rule declines with its reason, stores the decline, and leaves the budget alone. */
class PolicyDeclineTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void frozenCardIsDeclined() {
		long team = data.team(1_000_000);
		SwipeRequest swipe = TestData.swipe(data.card(team, "FROZEN", 500_000), 100_000);

		assertDeclined(swipe, CARD_FROZEN);
		assertThat(data.available(team)).isEqualTo(1_000_000);
	}

	@Test
	void blockedCategoryIsDeclined() {
		long team = data.team(1_000_000);
		data.blockCategory(team, "5734");
		SwipeRequest swipe = TestData.swipe(data.card(team), 100_000);

		assertDeclined(swipe, CATEGORY_BLOCKED);
		assertThat(data.available(team)).isEqualTo(1_000_000);
	}

	@Test
	void onePaisaOverTheCardLimitIsDeclined() {
		long team = data.team(1_000_000);
		SwipeRequest swipe = TestData.swipe(data.card(team, "ACTIVE", 500_000), 500_001);

		assertDeclined(swipe, OVER_TRANSACTION_LIMIT);
		assertThat(data.available(team)).isEqualTo(1_000_000);
	}

	@Test
	void amountExactlyAtTheCardLimitIsApproved() {
		long team = data.team(1_000_000);
		SwipeRequest swipe = TestData.swipe(data.card(team, "ACTIVE", 500_000), 500_000);

		assertThat(service.authorize(swipe)).isEqualTo(SwipeResponse.approved(swipe.networkAuthId()));
		assertThat(data.available(team)).isEqualTo(500_000);
	}

	@Test
	void unknownCardIsDeclinedAndNotStored() {
		SwipeRequest swipe = TestData.swipe(999_999_999L, 100_000);

		assertThat(service.authorize(swipe)).isEqualTo(SwipeResponse.declined(swipe.networkAuthId(), UNKNOWN_CARD));
		assertThat(data.storedRows(swipe.networkAuthId())).isZero();
	}

	private void assertDeclined(SwipeRequest swipe, DeclineReason reason) {
		SwipeResponse declined = SwipeResponse.declined(swipe.networkAuthId(), reason);
		assertThat(service.authorize(swipe)).isEqualTo(declined);
		assertThat(service.authorize(swipe)).isEqualTo(declined); // a replay keeps the decline: never an approval
		assertThat(jdbc.sql("SELECT status, decline_reason FROM authorizations WHERE network_auth_id = :id")
			.param("id", swipe.networkAuthId())
			.query()
			.singleRow()).containsEntry("status", "DECLINED").containsEntry("decline_reason", reason.name());
	}

}
