package dev.spendcontrol;

import static dev.spendcontrol.alert.AlertSender.backoff;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

/** The wait before retrying an alert: 1 s, 2 s, 4 s and so on, up to a cap. */
class AlertBackoffTest {

	private static final Duration CAP = Duration.ofSeconds(60);

	@Test
	void doublesFromOneSecondUpToTheCap() {
		assertThat(backoff(1, CAP)).isEqualTo(Duration.ofSeconds(1));
		assertThat(backoff(2, CAP)).isEqualTo(Duration.ofSeconds(2));
		assertThat(backoff(3, CAP)).isEqualTo(Duration.ofSeconds(4));
		assertThat(backoff(6, CAP)).isEqualTo(Duration.ofSeconds(32));
		assertThat(backoff(7, CAP)).isEqualTo(CAP);
	}

	@Test
	void manyAttemptsDoNotOverflow() {
		assertThat(backoff(1_000, CAP)).isEqualTo(CAP);
	}

	@Test
	void aSmallCapWins() {
		assertThat(backoff(3, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(1));
	}

}
