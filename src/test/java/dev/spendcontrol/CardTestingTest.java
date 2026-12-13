package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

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

	@Test
	void unfreezeUnknownCardIs404() {
		assertThat(mvc.post().uri("/cards/999999999/unfreeze")).hasStatus(HttpStatus.NOT_FOUND)
			.bodyJson()
			.extractingPath("$.detail")
			.isEqualTo("no such card"); // from the handler, not an unmapped path
	}

}
