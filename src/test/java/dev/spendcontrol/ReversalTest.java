package dev.spendcontrol;

import static org.assertj.core.api.Assertions.assertThat;

import dev.spendcontrol.authorization.SwipeRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Spec test 5 and the read endpoints: reversals by the network's id, safe to repeat. */
class ReversalTest extends IntegrationTest {

	@Test
	void reversalRestoresBudgetAndIsIdempotent() {
		long team = data.team(1_000_000);
		SwipeRequest swipe = TestData.swipe(data.card(team), 100_000);
		assertThat(post(swipe)).hasStatusOk().bodyJson().extractingPath("$.decision").isEqualTo("APPROVED");
		assertThat(data.available(team)).isEqualTo(900_000);

		assertThat(reverse(swipe.networkAuthId())).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("REVERSED");
		assertThat(data.available(team)).isEqualTo(1_000_000);

		assertThat(reverse(swipe.networkAuthId())).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("REVERSED");
		assertThat(data.available(team)).isEqualTo(1_000_000);

		// A replay still gets the original answer: the swipe was approved when the network asked.
		assertThat(post(swipe)).hasStatusOk().bodyJson().extractingPath("$.decision").isEqualTo("APPROVED");
		assertThat(data.available(team)).isEqualTo(1_000_000);

		assertThat(mvc.get().uri("/authorizations/{id}", swipe.networkAuthId())).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("REVERSED");
		assertThat(mvc.get().uri("/teams/{id}", team)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
				{"budgetMinor": 1000000, "availableMinor": 1000000, "heldMinor": 0}""");
	}

	@Test
	void reversingADeclineIs409() {
		long team = data.team(1_000_000);
		SwipeRequest overLimit = TestData.swipe(data.card(team, "ACTIVE", 500_000), 500_001);
		assertThat(post(overLimit)).hasStatusOk().bodyJson().extractingPath("$.decision").isEqualTo("DECLINED");

		assertThat(reverse(overLimit.networkAuthId())).hasStatus(HttpStatus.CONFLICT);
		assertThat(data.available(team)).isEqualTo(1_000_000);
	}

	@Test
	void unknownIdsAre404() {
		assertThat(reverse("nope")).hasStatus(HttpStatus.NOT_FOUND).hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
		assertThat(mvc.get().uri("/authorizations/nope")).hasStatus(HttpStatus.NOT_FOUND)
			.hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
		assertThat(mvc.get().uri("/teams/999999999")).hasStatus(HttpStatus.NOT_FOUND)
			.hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
	}

	private MvcTestResult post(SwipeRequest swipe) {
		return mvc.post()
			.uri("/authorizations")
			.contentType(MediaType.APPLICATION_JSON)
			.content(TestData.json(swipe))
			.exchange();
	}

	private MvcTestResult reverse(String networkAuthId) {
		return mvc.post().uri("/authorizations/{id}/reverse", networkAuthId).exchange();
	}

}
