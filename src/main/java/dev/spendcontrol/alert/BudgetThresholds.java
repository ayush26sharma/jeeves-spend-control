package dev.spendcontrol.alert;

import java.util.List;

/** Budget alert thresholds, in percent of the team budget. */
public final class BudgetThresholds {

	private static final List<Integer> THRESHOLDS = List.of(80, 100);

	private BudgetThresholds() {
	}

	/**
	 * The thresholds one swipe crossed: spent before × 100 < t × budget ≤ spent after × 100, in whole numbers.
	 * Swipes on a team take turns on its row, so their before/after ranges never overlap and exactly one swipe
	 * crosses each line.
	 */
	public static List<Integer> crossed(long budgetMinor, long spentBeforeMinor, long spentAfterMinor) {
		return THRESHOLDS.stream()
			.filter(t -> spentBeforeMinor * 100 < t * budgetMinor && t * budgetMinor <= spentAfterMinor * 100)
			.toList();
	}

}
