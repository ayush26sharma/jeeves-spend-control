package dev.spendcontrol.card;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Attempts 1..maxAttempts pass; later ones are declined; attempt freezeAt freezes the card. */
@ConfigurationProperties("spend.velocity")
public record VelocityProperties(int maxAttempts, int freezeAt, Duration window) {
}
