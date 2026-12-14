package dev.spendcontrol.card;

public record Card(long id, long teamId, String holderName, CardStatus status, long txnLimitMinor) {
}
