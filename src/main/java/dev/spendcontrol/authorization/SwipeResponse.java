package dev.spendcontrol.authorization;

/** The answer to the network. {@code reason} is null when approved. */
public record SwipeResponse(String networkAuthId, Decision decision, DeclineReason reason) {

	public static SwipeResponse approved(String networkAuthId) {
		return new SwipeResponse(networkAuthId, Decision.APPROVED, null);
	}

	public static SwipeResponse declined(String networkAuthId, DeclineReason reason) {
		return new SwipeResponse(networkAuthId, Decision.DECLINED, reason);
	}

}
