package dev.spendcontrol.authorization;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** A swipe as the card network sends it. Amounts are whole paise. */
public record SwipeRequest(
		@NotBlank String networkAuthId,
		@NotNull Long cardId,
		@NotNull @Positive Long amountMinor,
		@NotBlank String merchantName,
		@NotNull @Pattern(regexp = "\\d{4}") String mcc) {
}
