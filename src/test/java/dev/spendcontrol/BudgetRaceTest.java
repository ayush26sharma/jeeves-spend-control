package dev.spendcontrol;

import static dev.spendcontrol.authorization.Decision.APPROVED;
import static dev.spendcontrol.authorization.DeclineReason.BUDGET_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;

import dev.spendcontrol.authorization.AuthorizationService;
import dev.spendcontrol.authorization.SwipeResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Spec tests 1 and 6 side by side: 50 swipes of ₹1,000 released at once against a ₹10,000 budget, one per card.
 * The engine approves exactly 10. A naive read-then-write approves all 50.
 */
class BudgetRaceTest extends IntegrationTest {

	@Autowired
	AuthorizationService service;

	@Test
	void conditionalUpdateNeverOverspends() {
		long team = data.team(1_000_000);
		List<Long> cards = data.cards(team, 50);

		List<SwipeResponse> out = Concurrently.run(50,
				i -> service.authorize(TestData.swipe(cards.get(i), 100_000)));

		assertThat(out).filteredOn(r -> r.decision() == APPROVED).hasSize(10);
		assertThat(out).filteredOn(r -> r.reason() == BUDGET_EXCEEDED).hasSize(40);
		assertThat(data.available(team)).isZero();
		assertThat(data.approvedTotal(team)).isEqualTo(1_000_000); // budget − available = total approved
	}

	/** Test code only: the app has no unsafe path. The write is absolute, so it overspends instead of hitting the CHECK. */
	@Test
	void naiveReadThenWriteOverspends() {
		long team = data.team(1_000_000);
		List<Long> cards = data.cards(team, 50);
		CyclicBarrier allHaveRead = new CyclicBarrier(50);

		List<Boolean> approved = Concurrently.run(50, i -> {
			long available = jdbc.sql("SELECT available_minor FROM teams WHERE id = :id")
				.param("id", team)
				.query(Long.class)
				.single();
			await(allHaveRead);
			if (available < 100_000) {
				return false;
			}
			jdbc.sql("UPDATE teams SET available_minor = :computed WHERE id = :id")
				.param("computed", available - 100_000)
				.param("id", team)
				.update();
			jdbc.sql("""
					INSERT INTO authorizations (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc, status)
					VALUES (:id, :card, :team, 100000, 'Test Merchant', '5734', 'APPROVED')""")
				.param("id", UUID.randomUUID().toString())
				.param("card", cards.get(i))
				.param("team", team)
				.update();
			return true;
		});

		assertThat(approved).filteredOn(a -> a).hasSize(50);
		assertThat(data.approvedTotal(team)).isGreaterThan(1_000_000)
			.isNotEqualTo(1_000_000 - data.available(team));
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await();
		}
		catch (InterruptedException | BrokenBarrierException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
