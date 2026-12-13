package dev.spendcontrol;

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

/** Spec test 2: the network may send the same request many times at once; it takes effect once. */
class DuplicateSwipeTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void parallelCopiesOfOneSwipeTakeEffectOnce() throws Exception {
		long team = data.team(1_000_000);
		long card = data.card(team);
		SwipeRequest same = TestData.swipe(card, 100_000);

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
		assertThat(data.available(team)).isEqualTo(900_000);
	}

}
