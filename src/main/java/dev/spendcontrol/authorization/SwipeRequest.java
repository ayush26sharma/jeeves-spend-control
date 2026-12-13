package dev.spendcontrol.authorization;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/**
 * A swipe as the card network sends it. Amounts are whole paise. The networkAuthId must be a plain token: it is used
 * as a URL path segment (reverse, GET) and inside an HTTP header (the alert's Idempotency-Key).
 */
public record SwipeRequest(
		@NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String networkAuthId,
		@NotNull Long cardId,
		@NotNull @Positive Long amountMinor,
		@NotBlank String merchantName,
		@NotNull @Pattern(regexp = "\\d{4}") String mcc) {
}
