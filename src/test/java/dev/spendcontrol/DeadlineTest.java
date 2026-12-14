package dev.spendcontrol;

import static dev.spendcontrol.authorization.DeclineReason.SYSTEM_ERROR;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeRequest;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Spec test 8, with the production settings (no profile): a swipe stuck behind a held row is still answered,
 * DECLINED SYSTEM_ERROR, in under 1.5 s, with nothing stored and the budget untouched.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, TestData.class })
class DeadlineTest {

	@Autowired
	AuthorizationService service;

	@Autowired
	TestData data;

	@Test
	void heldTeamRowIsAnsweredInTime() throws Exception {
		long team = data.team(1_000_000);
		SwipeRequest swipe = TestData.swipe(data.card(team), 100_000);

		try (Connection teamHolder = data.holdRow("teams", team)) {
			assertSystemErrorInTime(swipe);
			teamHolder.rollback();
		}
		assertNothingChanged(swipe, team);
	}

	/**
	 * The card row is held for 600 ms and the team row throughout. With the lock_timeout cap the swipe gives up on
	 * the card after 0.3 s. Without it, Spring's 1 s transaction timeout applies to each statement in whole
	 * seconds, rounded up: the swipe would wait for the card, then get a fresh second for the team row, and answer
	 * at about 1.6 s.
	 */
	@Test
	void twoLockWaitsAreAnsweredInTime() throws Exception {
		long team = data.team(1_000_000);
		long card = data.card(team);
		SwipeRequest swipe = TestData.swipe(card, 100_000);

		try (Connection teamHolder = data.holdRow("teams", team); Connection cardHolder = data.holdRow("cards", card)) {
			CompletableFuture<Void> releaseCard = CompletableFuture.runAsync(() -> rollback(cardHolder),
					CompletableFuture.delayedExecutor(600, MILLISECONDS));
			assertSystemErrorInTime(swipe);
			releaseCard.join();
			teamHolder.rollback();
		}
		assertNothingChanged(swipe, team);
	}

	private void assertSystemErrorInTime(SwipeRequest swipe) {
		long start = System.nanoTime();
		SwipeResponse response = service.authorize(swipe);
		Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

		assertThat(response).isEqualTo(SwipeResponse.declined(swipe.networkAuthId(), SYSTEM_ERROR));
		assertThat(elapsed).isLessThan(Duration.ofMillis(1500));
	}

	private void assertNothingChanged(SwipeRequest swipe, long team) {
		assertThat(data.storedRows(swipe.networkAuthId())).isZero();
		assertThat(data.available(team)).isEqualTo(1_000_000);
	}

	private static void rollback(Connection connection) {
		try {
			connection.rollback();
		}
		catch (SQLException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
