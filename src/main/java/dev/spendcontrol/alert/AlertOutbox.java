package dev.spendcontrol.alert;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The alerts table. Raising happens inside the swipe's transaction; ON CONFLICT keeps each event to one row. */
@Repository
public class AlertOutbox {

	private final JdbcClient jdbc;

	public AlertOutbox(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Raises an alert for each threshold this swipe crossed. Key BUDGET_80:<teamId> / BUDGET_100:<teamId>. */
	public void raiseBudgetCrossings(long teamId, long budgetMinor, long availableAfterMinor, long amountMinor,
			String networkAuthId) {
		long spentAfter = budgetMinor - availableAfterMinor;
		long spentBefore = spentAfter - amountMinor;
		for (int threshold : BudgetThresholds.crossed(budgetMinor, spentBefore, spentAfter)) {
			String type = "BUDGET_" + threshold;
			jdbc.sql("""
					INSERT INTO alerts (event_key, type, payload)
					VALUES (:key, :type, jsonb_build_object('type', :type, 'teamId', :teamId,
					        'thresholdPercent', :threshold, 'budgetMinor', :budget, 'availableMinor', :available,
					        'networkAuthId', :networkAuthId))
					ON CONFLICT (event_key) DO NOTHING""")
				.param("key", type + ":" + teamId)
				.param("type", type)
				.param("teamId", teamId)
				.param("threshold", threshold)
				.param("budget", budgetMinor)
				.param("available", availableAfterMinor)
				.param("networkAuthId", networkAuthId)
				.update();
		}
	}

	/** Key CARD_FROZEN:<networkAuthId of the swipe that froze it>, so a later freeze raises a new alert. */
	public void raiseCardFrozen(long cardId, long teamId, String networkAuthId) {
		jdbc.sql("""
				INSERT INTO alerts (event_key, type, payload)
				VALUES (:key, 'CARD_FROZEN', jsonb_build_object('type', 'CARD_FROZEN', 'cardId', :cardId,
				        'teamId', :teamId, 'networkAuthId', :networkAuthId))
				ON CONFLICT (event_key) DO NOTHING""")
			.param("key", "CARD_FROZEN:" + networkAuthId)
			.param("cardId", cardId)
			.param("teamId", teamId)
			.param("networkAuthId", networkAuthId)
			.update();
	}

	/** Undelivered alerts whose retry time has come, oldest first. */
	public List<PendingAlert> due(int limit) {
		return jdbc.sql("""
				SELECT id, event_key, payload::text AS payload, attempts FROM alerts
				WHERE delivered_at IS NULL AND next_attempt_at <= now()
				ORDER BY id LIMIT :limit""")
			.param("limit", limit)
			.query((rs, rowNum) -> new PendingAlert(rs.getLong("id"), rs.getString("event_key"),
					rs.getString("payload"), rs.getInt("attempts")))
			.list();
	}

	public void markDelivered(long id) {
		jdbc.sql("UPDATE alerts SET delivered_at = now() WHERE id = :id").param("id", id).update();
	}

	public void markFailed(long id, String error, Duration retryIn) {
		jdbc.sql("""
				UPDATE alerts SET attempts = attempts + 1, last_error = :error,
				       next_attempt_at = now() + interval '1 millisecond' * :retryMillis
				WHERE id = :id""")
			.param("error", error)
			.param("retryMillis", retryIn.toMillis())
			.param("id", id)
			.update();
	}

	public record PendingAlert(long id, String eventKey, String payload, int attempts) {
	}

	public List<AlertView> list() {
		return jdbc.sql("""
				SELECT id, event_key, type, attempts, last_error, created_at, next_attempt_at, delivered_at
				FROM alerts ORDER BY id""")
			.query((rs, rowNum) -> new AlertView(rs.getLong("id"), rs.getString("event_key"), rs.getString("type"),
					rs.getInt("attempts"), rs.getString("last_error"), rs.getObject("created_at", OffsetDateTime.class),
					rs.getObject("next_attempt_at", OffsetDateTime.class),
					rs.getObject("delivered_at", OffsetDateTime.class)))
			.list();
	}

	/** {@code deliveredAt} is null until the webhook accepted it. */
	public record AlertView(long id, String eventKey, String type, int attempts, String lastError,
			OffsetDateTime createdAt, OffsetDateTime nextAttemptAt, OffsetDateTime deliveredAt) {
	}

}
