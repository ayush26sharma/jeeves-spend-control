package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static dev.spendcontrol.authorization.DeclineReason.VELOCITY_LIMIT;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Spec test 9: a burst of small charges on one card, the way fraudsters test stolen card numbers. */
class CardTestingTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void burstOnOneCardFreezesItAtTheTenthAttempt() {
		long team = data.team(1_000_000);
		long card = data.card(team);
		long otherCard = data.card(team);

		List<SwipeResponse> out = Concurrently.run(30, i -> service.authorize(TestData.swipe(card, 1_000)));

		Map<String, Long> byOutcome = out.stream()
			.collect(groupingBy(r -> (r.reason() != null) ? r.reason().name() : r.decision().name(), counting()));
		assertThat(byOutcome).containsExactlyInAnyOrderEntriesOf(
				Map.of("APPROVED", 5L, "VELOCITY_LIMIT", 4L, "VELOCITY_FREEZE", 1L, "CARD_FROZEN", 20L));
		assertThat(data.cardStatus(card)).isEqualTo("FROZEN");
		assertThat(data.alertTypes(team)).containsExactly("CARD_FROZEN");

		// The limit is per card: the team's other card is unaffected.
		assertThat(service.authorize(TestData.swipe(otherCard, 1_000)).decision()).isEqualTo(APPROVED);

		assertThat(mvc.post().uri("/cards/{id}/unfreeze", card)).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("ACTIVE");
		assertThat(service.authorize(TestData.swipe(card, 1_000)).decision()).isEqualTo(APPROVED);
	}

	/**
	 * Swipes whose transaction began before an unfreeze, but which reach the card lock after it, must still count.
	 * A table lock holds 10 swipes at their first statement while the card is unfrozen, then lets them go.
	 */
	@Test
	void swipesInFlightDuringAnUnfreezeStillCount() throws Exception {
		long team = data.team(10_000_000);
		long card = data.card(team);
		IntStream.range(0, 10).forEach(i -> service.authorize(TestData.swipe(card, 1_000)));
		assertThat(data.cardStatus(card)).isEqualTo("FROZEN");

		List<SwipeResponse> inFlight;
		try (Connection blocker = data.openTransaction(); Statement sql = blocker.createStatement()) {
			sql.execute("LOCK TABLE authorizations IN ACCESS EXCLUSIVE MODE");
			CompletableFuture<List<SwipeResponse>> burst = CompletableFuture
				.supplyAsync(() -> Concurrently.run(10, i -> service.authorize(TestData.swipe(card, 1_000))));
			await().atMost(Duration.ofSeconds(3)).until(() -> data.lockWaiters() >= 10);
			assertThat(mvc.post().uri("/cards/{id}/unfreeze", card)).hasStatusOk();
			blocker.rollback();
			inFlight = burst.join();
		}
		List<SwipeResponse> later = IntStream.range(0, 10)
			.mapToObj(i -> service.authorize(TestData.swipe(card, 1_000)))
			.toList();

		long approvedAfterUnfreeze = Stream.concat(inFlight.stream(), later.stream())
			.filter(r -> r.decision() == APPROVED)
			.count();
		assertThat(approvedAfterUnfreeze).isEqualTo(5);
	}

	/**
	 * An unfreeze that waits behind swipes still holding the card must take its timestamp after it gets the card.
	 * Otherwise the declines that drained ahead of it count against the reactivated card, and the next swipe
	 * freezes it again.
	 */
	@Test
	void unfreezeStampsItsTimeAfterTakingTheCard() throws Exception {
		long team = data.team(10_000_000);
		long card = data.card(team);
		IntStream.range(0, 10).forEach(i -> service.authorize(TestData.swipe(card, 1_000)));
		assertThat(data.cardStatus(card)).isEqualTo("FROZEN");

		try (Connection swipesAhead = data.holdRow("cards", card); Statement sql = swipesAhead.createStatement()) {
			CompletableFuture<MvcTestResult> unfreeze = CompletableFuture
				.supplyAsync(() -> mvc.post().uri("/cards/{id}/unfreeze", card).exchange());
			await().atMost(Duration.ofSeconds(3)).until(() -> data.lockWaiters() >= 1);
			// Nine more declines drain ahead of the waiting unfreeze, stamped the way real swipes are.
			for (int i = 0; i < 9; i++) {
				sql.executeUpdate("""
						INSERT INTO authorizations (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc,
						  status, decline_reason, created_at, updated_at)
						VALUES ('%s', %d, %d, 1000, 'Test Merchant', '5734', 'DECLINED', 'CARD_FROZEN',
						  clock_timestamp(), clock_timestamp())""".formatted(UUID.randomUUID(), card, team));
			}
			swipesAhead.commit();
			assertThat(unfreeze.join()).hasStatusOk();
		}

		assertThat(service.authorize(TestData.swipe(card, 1_000)).decision()).isEqualTo(APPROVED);
	}

	/** Only attempts in the last 60 s count. */
	@Test
	void attemptsOlderThanTheWindowDoNotCount() {
		long team = data.team(10_000_000);
		long recentCard = data.card(team);
		long staleCard = data.card(team);
		data.pastAttempts(recentCard, 5, 59);
		data.pastAttempts(staleCard, 5, 61);

		assertThat(service.authorize(TestData.swipe(recentCard, 1_000)).reason()).isEqualTo(VELOCITY_LIMIT);
		assertThat(service.authorize(TestData.swipe(staleCard, 1_000)).decision()).isEqualTo(APPROVED);
	}

	@Test
	void unfreezeUnknownCardIs404() {
		assertThat(mvc.post().uri("/cards/999999999/unfreeze")).hasStatus(HttpStatus.NOT_FOUND)
			.bodyJson()
			.extractingPath("$.detail")
			.isEqualTo("no such card"); // from the handler, not an unmapped path
	}

}
