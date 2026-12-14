package dev.spendcontrol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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

	/**
	 * A reversal that races its swipe's commit must never answer 200 while the swipe is still APPROVED, which would
	 * release nothing. A test-only trigger pauses every UPDATE of authorizations for 0.5 s, and the swipe commits
	 * inside that pause.
	 */
	@Test
	void reversalRacingItsSwipesCommitNeverAnswersApproved() throws Exception {
		long team = data.team(1_000_000);
		long card = data.card(team);
		String id = UUID.randomUUID().toString();
		jdbc.sql("""
				CREATE OR REPLACE FUNCTION pause_half_a_second() RETURNS trigger LANGUAGE plpgsql
				AS $$ BEGIN PERFORM pg_sleep(0.5); RETURN NULL; END $$""").update();
		jdbc.sql("""
				CREATE TRIGGER pause_updates AFTER UPDATE ON authorizations
				FOR EACH STATEMENT EXECUTE FUNCTION pause_half_a_second()""").update();
		try {
			MvcTestResult raced;
			try (Connection swipe = data.openTransaction(); Statement sql = swipe.createStatement()) {
				// A swipe that has reserved its money and inserted its row, but not committed yet.
				sql.executeUpdate("UPDATE teams SET available_minor = available_minor - 100000 WHERE id = " + team);
				sql.executeUpdate("""
						INSERT INTO authorizations (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc, status)
						VALUES ('%s', %d, %d, 100000, 'Test Merchant', '5734', 'APPROVED')""".formatted(id, card, team));
				CompletableFuture<MvcTestResult> reversal = CompletableFuture.supplyAsync(() -> reverse(id));
				await().atMost(Duration.ofSeconds(2)).until(() -> reversal.isDone() || data.sleepingSessions() > 0);
				swipe.commit();
				raced = reversal.join();
			}
			// The reversal came before the swipe was visible: 404, so the network re-sends it.
			assertThat(raced).hasStatus(HttpStatus.NOT_FOUND);
		}
		finally {
			jdbc.sql("DROP TRIGGER pause_updates ON authorizations").update();
		}

		assertThat(reverse(id)).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("REVERSED");
		assertThat(data.available(team)).isEqualTo(1_000_000);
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
