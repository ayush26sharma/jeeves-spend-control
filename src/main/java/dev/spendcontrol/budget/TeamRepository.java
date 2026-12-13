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

	public void release(long teamId, long amountMinor) {
		jdbc.sql("UPDATE teams SET available_minor = available_minor + :amount WHERE id = :teamId")
			.param("amount", amountMinor)
			.param("teamId", teamId)
			.update();
	}

	/** One statement, so all three numbers share one snapshot and budget − available = held can be checked any time. */
	public Optional<TeamView> view(long teamId) {
		return jdbc.sql("""
				SELECT t.id, t.name, t.budget_minor, t.available_minor,
				       (SELECT coalesce(sum(a.amount_minor), 0) FROM authorizations a
				         WHERE a.team_id = t.id AND a.status = 'APPROVED') AS held_minor
				FROM teams t WHERE t.id = :id""")
			.param("id", teamId)
			.query((rs, rowNum) -> new TeamView(rs.getLong("id"), rs.getString("name"), rs.getLong("budget_minor"),
					rs.getLong("available_minor"), rs.getLong("held_minor")))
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

	/** {@code heldMinor} is the sum of APPROVED amounts. */
	public record TeamView(long id, String name, long budgetMinor, long availableMinor, long heldMinor) {
	}

}
