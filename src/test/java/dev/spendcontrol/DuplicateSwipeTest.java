package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeRequest;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Spec test 2: the network may send the same request many times at once; it takes effect once. That includes its
 * alerts: a losing copy rolls back the money it reserved and any alert it raised.
 */
class DuplicateSwipeTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void parallelCopiesOfOneSwipeTakeEffectOnce() throws Exception {
		long team = data.team(1_000_000);
		long card = data.card(team, "ACTIVE", 1_000_000);
		assertThat(service.authorize(TestData.swipe(card, 600_000)).decision()).isEqualTo(APPROVED); // 60% spent
		// This swipe takes spend to 80%. A losing copy reaches 100% and raises BUDGET_100 before its insert fails.
		SwipeRequest same = TestData.swipe(card, 200_000);

		List<SwipeResponse> out;
		try (Connection cardHolder = data.holdRow("cards", card)) {
			// Every copy gets past the replay check and queues on the card lock before any of them can commit.
			CompletableFuture<List<SwipeResponse>> copies = CompletableFuture
				.supplyAsync(() -> Concurrently.run(10, i -> service.authorize(same)));
			await().atMost(Duration.ofSeconds(5)).until(() -> data.lockWaiters() >= 10);
			cardHolder.rollback();
			out = copies.join();
		}

		assertThat(out).containsOnly(SwipeResponse.approved(same.networkAuthId()));
		assertThat(data.storedRows(same.networkAuthId())).isEqualTo(1);
		assertThat(data.available(team)).isEqualTo(200_000);
		assertThat(data.alertTypes(team)).containsExactly("BUDGET_80");
	}

}
