package dev.spendcontrol;

import static dev.spendcontrol.alert.BudgetThresholds.crossed;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Which budget thresholds (80%, 100%) a swipe crossed, from the spend before and after it. Whole numbers only. */
class BudgetThresholdsTest {

	@Test
	void aThresholdIsCrossedOnlyByTheSwipeThatReachesIt() {
		assertThat(crossed(1_000_000, 700_000, 800_000)).containsExactly(80); // landing exactly on 80% counts
		assertThat(crossed(1_000_000, 800_000, 900_000)).isEmpty(); // already past 80
		assertThat(crossed(1_000_000, 900_000, 1_000_000)).containsExactly(100);
		assertThat(crossed(1_000_000, 0, 799_999)).isEmpty();
	}

	@Test
	void oneSwipeCanCrossBoth() {
		assertThat(crossed(1_000_000, 790_000, 1_000_000)).containsExactly(80, 100);
	}

	@Test
	void noRoundingWhenTheThresholdIsNotAWholeNumberOfPaise() {
		assertThat(crossed(1_001, 800, 801)).containsExactly(80); // 80% of 1,001 paise is 800.8
	}

}
