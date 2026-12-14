package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Spec test 10: each budget alert is raised exactly once, even under a burst and after re-crossing. */
class BudgetAlertsTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void burstRaisesEachThresholdOnce() {
		long team = data.team(1_000_000);
		List<Long> cards = data.cards(team, 50);
		List<SwipeResponse> out = Concurrently.run(50,
				i -> service.authorize(TestData.swipe(cards.get(i), 100_000)));

		assertThat(data.alertTypes(team)).containsExactly("BUDGET_80", "BUDGET_100");

		// Spend drops back to 70%, then crosses 80% again: the unique event key means no second alert.
		out.stream()
			.filter(r -> r.decision() == APPROVED)
			.limit(3)
			.forEach(r -> service.reverse(r.networkAuthId()));
		assertThat(data.available(team)).isEqualTo(300_000);
		assertThat(service.authorize(TestData.swipe(data.card(team), 100_000)).decision()).isEqualTo(APPROVED);

		assertThat(data.alertTypes(team)).containsExactly("BUDGET_80", "BUDGET_100");
		assertThat(mvc.get().uri("/alerts")).hasStatusOk()
			.bodyJson()
			.extractingPath("$[*].eventKey")
			.asArray()
			.contains("BUDGET_80:" + team, "BUDGET_100:" + team);
	}

	@Test
	void oneSwipeCanCrossBothThresholds() {
		long team = data.team(1_000_000);
		long card = data.card(team, "ACTIVE", 1_000_000);

		assertThat(service.authorize(TestData.swipe(card, 790_000)).decision()).isEqualTo(APPROVED);
		assertThat(data.alertTypes(team)).isEmpty();

		assertThat(service.authorize(TestData.swipe(card, 210_000)).decision()).isEqualTo(APPROVED);
		assertThat(data.alertTypes(team)).containsExactly("BUDGET_80", "BUDGET_100");
	}

}
