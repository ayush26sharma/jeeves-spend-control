package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Map;

import dev.spendcontrol.authorization.AuthorizationService;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.springframework.beans.factory.annotation.Autowired;

/** Spec test 11: an alert raised while the receiver is failing waits, retries, and arrives once it recovers. */
class AlertDeliveryTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void alertSurvivesAReceiverOutage() throws Exception {
		long team = data.team(100_000);
		String key = "BUDGET_80:" + team;
		TestAlertReceiver.setDown(true);
		try {
			assertThat(service.authorize(TestData.swipe(data.card(team), 80_000)).decision()).isEqualTo(APPROVED);

			await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
				Map<String, Object> alert = alert(key);
				assertThat((Integer) alert.get("attempts")).isGreaterThanOrEqualTo(2);
				assertThat(alert.get("delivered_at")).isNull();
				assertThat((String) alert.get("last_error")).contains("503");
			});

			TestAlertReceiver.setDown(false);
			await().atMost(Duration.ofSeconds(5)).until(() -> alert(key).get("delivered_at") != null);

			assertThat(TestAlertReceiver.received(key)).isGreaterThanOrEqualTo(1);
			assertThat(TestAlertReceiver.processed(key)).isEqualTo(1);
			JSONAssert.assertEquals("""
					{"type": "BUDGET_80", "teamId": %d, "thresholdPercent": 80, "budgetMinor": 100000,
					 "availableMinor": 20000}""".formatted(team), TestAlertReceiver.body(key), false);
		}
		finally {
			TestAlertReceiver.setDown(false);
		}
	}

	private Map<String, Object> alert(String key) {
		return jdbc.sql("SELECT attempts, delivered_at, last_error FROM alerts WHERE event_key = :key")
			.param("key", key)
			.query()
			.singleRow();
	}

}
