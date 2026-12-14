package dev.spendcontrol.authorization;

/** A stored authorization's state. Only APPROVED holds money; a reversal turns it into REVERSED. */
public enum AuthorizationStatus {

	APPROVED, DECLINED, REVERSED

}
