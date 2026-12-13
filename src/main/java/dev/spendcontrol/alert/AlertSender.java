package dev.spendcontrol.alert;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;

import dev.spendcontrol.alert.AlertOutbox.PendingAlert;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Posts due alerts from the outbox to the webhook, retrying with backoff until delivered. Each database call is
 * its own short statement, so no transaction is open during the HTTP call. Delivery is at least once (a crash
 * between a successful post and marking it delivered re-sends it); the Idempotency-Key lets the receiver drop
 * repeats, which makes it effectively once.
 */
@Component
public class AlertSender {

	private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(2);

	private static final int BATCH = 100;

	private final AlertOutbox outbox;

	private final AlertProperties properties;

	private final HttpClient http = HttpClient.newBuilder()
		.version(HttpClient.Version.HTTP_1_1)
		.connectTimeout(HTTP_TIMEOUT)
		.build();

	public AlertSender(AlertOutbox outbox, AlertProperties properties) {
		this.outbox = outbox;
		this.properties = properties;
	}

	@Scheduled(fixedDelayString = "${spend.alerts.poll-interval}")
	public void sendDue() {
		for (PendingAlert alert : outbox.due(BATCH)) {
			try {
				HttpResponse<Void> response = http.send(HttpRequest.newBuilder(properties.webhookUrl())
					.timeout(HTTP_TIMEOUT)
					.header("Content-Type", "application/json")
					.header("Idempotency-Key", alert.eventKey())
					.POST(BodyPublishers.ofString(alert.payload()))
					.build(), BodyHandlers.discarding());
				if (response.statusCode() / 100 == 2) {
					outbox.markDelivered(alert.id());
				}
				else {
					retryLater(alert, "HTTP " + response.statusCode());
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
			catch (Exception ex) { // receiver down, slow or unreachable: this alert waits, the rest go on
				retryLater(alert, ex.toString());
			}
		}
	}

	private void retryLater(PendingAlert alert, String error) {
		outbox.markFailed(alert.id(), error, backoff(alert.attempts() + 1, properties.backoffCap()));
	}

	/** 1 s × 2^(attempts − 1), capped. The exponent is clamped first, so huge attempt counts can't overflow. */
	public static Duration backoff(int attempts, Duration cap) {
		int exponent = Math.min(Math.max(attempts - 1, 0), 30);
		Duration delay = Duration.ofSeconds(1L << exponent);
		return (delay.compareTo(cap) < 0) ? delay : cap;
	}

}
