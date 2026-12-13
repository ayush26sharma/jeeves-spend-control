package dev.spendcontrol.authorization;

import java.time.OffsetDateTime;

/** A row of the authorizations table. */
public record StoredAuthorization(String networkAuthId, long cardId, long teamId, long amountMinor, String merchantName,
		String mcc, AuthorizationStatus status, DeclineReason declineReason, OffsetDateTime createdAt,
		OffsetDateTime updatedAt) {
}
