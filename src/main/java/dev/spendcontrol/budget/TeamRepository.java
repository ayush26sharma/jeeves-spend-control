package dev.spendcontrol.budget;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TeamRepository {

	private final JdbcClient jdbc;

	public TeamRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Checks and deducts in one statement. Postgres locks the team row, so concurrent swipes on a team take turns,
	 * and each re-checks {@code available_minor >= :amount} against the latest value. Empty = not enough left.
	 */
	public Optional<Reservation> reserve(long teamId, long amountMinor) {
		return jdbc.sql("""
				UPDATE teams SET available_minor = available_minor - :amount
				WHERE id = :teamId AND available_minor >= :amount
				RETURNING budget_minor, available_minor""")
			.param("amount", amountMinor)
			.param("teamId", teamId)
			.query((rs, rowNum) -> new Reservation(rs.getLong("budget_minor"), rs.getLong("available_minor")))
			.optional();
	}

	public boolean blocksCategory(long teamId, String mcc) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM blocked_categories WHERE team_id = :teamId AND mcc = :mcc)")
			.param("teamId", teamId)
			.param("mcc", mcc)
			.query(Boolean.class)
			.single();
	}

	/** The team's budget and what is left after a reservation. */
	public record Reservation(long budgetMinor, long availableMinor) {
	}

}
