package dev.spendcontrol;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Spec test 3 and the HTTP contract of POST /authorizations. */
class SwipeApiTest extends IntegrationTest {

	@Test
	void approvedSwipeAnswers200WithItsDecision() {
		long card = data.card(data.team(1_000_000));
		String id = UUID.randomUUID().toString();

		assertThat(post(swipeJson(id, card, "100000", "5734"))).hasStatusOk()
			.bodyJson()
			.isStrictlyEqualTo("""
					{"networkAuthId": "%s", "decision": "APPROVED", "reason": null}""".formatted(id));
	}

	@Test
	void replayGetsTheSameAnswerAndChargesOnce() throws Exception {
		long team = data.team(1_000_000);
		String body = swipeJson(UUID.randomUUID().toString(), data.card(team), "100000", "5734");

		String first = post(body).getResponse().getContentAsString();
		assertThat(post(body)).hasStatusOk().bodyText().isEqualTo(first);
		assertThat(data.available(team)).isEqualTo(900_000);
	}

	@Test
	void reusedIdWithADifferentAmountIs409() {
		long card = data.card(data.team(1_000_000));
		String id = UUID.randomUUID().toString();
		assertThat(post(swipeJson(id, card, "100000", "5734"))).hasStatusOk();

		assertThat(post(swipeJson(id, card, "200000", "5734"))).hasStatus(HttpStatus.CONFLICT);
	}

	@Test
	void zeroOrNegativeAmountIs400() {
		long card = data.card(data.team(1_000_000));

		assertThat(post(swipeJson(UUID.randomUUID().toString(), card, "0", "5734"))).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(post(swipeJson(UUID.randomUUID().toString(), card, "-5", "5734"))).hasStatus(HttpStatus.BAD_REQUEST);
	}

	@Test
	void fractionalAmountIs400AndNeverTruncated() {
		long card = data.card(data.team(1_000_000));
		String id = UUID.randomUUID().toString();

		assertThat(post(swipeJson(id, card, "10.5", "5734"))).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(data.storedRows(id)).isZero();
	}

	@Test
	void missingCardOrMalformedCategoryIs400() {
		long card = data.card(data.team(1_000_000));

		assertThat(post("""
				{"networkAuthId": "%s", "amountMinor": 100000, "merchantName": "Test Merchant", "mcc": "5734"}"""
			.formatted(UUID.randomUUID()))).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(post(swipeJson(UUID.randomUUID().toString(), card, "100000", "12a"))).hasStatus(HttpStatus.BAD_REQUEST);
	}

	private MvcTestResult post(String json) {
		return mvc.post().uri("/authorizations").contentType(MediaType.APPLICATION_JSON).content(json).exchange();
	}

	/** Raw JSON, so tests can send amounts the Java types would never allow. */
	private static String swipeJson(String networkAuthId, long cardId, String amountMinor, String mcc) {
		return """
				{"networkAuthId": "%s", "cardId": %d, "amountMinor": %s, "merchantName": "Test Merchant", "mcc": "%s"}"""
			.formatted(networkAuthId, cardId, amountMinor, mcc);
	}

}
