package dev.spendcontrol.authorization;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AuthorizationRepository {

	private final JdbcClient jdbc;

	public AuthorizationRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Optional<StoredAuthorization> find(String networkAuthId) {
		return jdbc.sql("""
				SELECT network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc, status, decline_reason,
				       created_at, updated_at
				FROM authorizations WHERE network_auth_id = :id""")
			.param("id", networkAuthId)
			.query(AuthorizationRepository::toStored)
			.optional();
	}

	/**
	 * A plain insert: a duplicate networkAuthId fails here, and its whole transaction rolls back. The time is the
	 * clock at the insert, which runs under the card lock, not now() (the transaction's start). A swipe that started
	 * before an unfreeze but reached the card after it still counts toward velocity.
	 */
	public void insert(SwipeRequest req, long teamId, AuthorizationStatus status, DeclineReason reason) {
		jdbc.sql("""
				INSERT INTO authorizations
				  (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc, status, decline_reason,
				   created_at, updated_at)
				VALUES (:id, :cardId, :teamId, :amount, :merchant, :mcc, :status, :reason,
				        clock_timestamp(), clock_timestamp())""")
			.param("id", req.networkAuthId())
			.param("cardId", req.cardId())
			.param("teamId", teamId)
			.param("amount", req.amountMinor())
			.param("merchant", req.merchantName())
			.param("mcc", req.mcc())
			.param("status", status.name())
			.param("reason", (reason != null) ? reason.name() : null, Types.VARCHAR)
			.update();
	}

	/**
	 * This card's stored attempts, approved or declined, in the window and since its last unfreeze. One clock
	 * throughout: the database's clock_timestamp(), the same one that stamps each attempt. Exact because the caller
	 * holds the card's row lock.
	 */
	public int attemptsInWindow(long cardId, Duration window) {
		return jdbc.sql("""
				SELECT count(*) FROM authorizations a JOIN cards c ON c.id = a.card_id
				WHERE a.card_id = :cardId
				  AND a.created_at > clock_timestamp() - interval '1 second' * :windowSeconds
				  AND (c.velocity_since IS NULL OR a.created_at > c.velocity_since)""")
			.param("cardId", cardId)
			.param("windowSeconds", window.toSeconds())
			.query(Integer.class)
			.single();
	}

	/** Flips APPROVED to REVERSED, once. Empty when the row is not APPROVED: already reversed, declined or unknown. */
	public Optional<Reversal> markReversed(String networkAuthId) {
		return jdbc.sql("""
				UPDATE authorizations SET status = 'REVERSED', updated_at = now()
				WHERE network_auth_id = :id AND status = 'APPROVED'
				RETURNING team_id, amount_minor""")
			.param("id", networkAuthId)
			.query((rs, rowNum) -> new Reversal(rs.getLong("team_id"), rs.getLong("amount_minor")))
			.optional();
	}

	/** The hold a reversal releases, and the team it goes back to. */
	public record Reversal(long teamId, long amountMinor) {
	}

	private static StoredAuthorization toStored(ResultSet rs, int rowNum) throws SQLException {
		String reason = rs.getString("decline_reason");
		return new StoredAuthorization(rs.getString("network_auth_id"), rs.getLong("card_id"), rs.getLong("team_id"),
				rs.getLong("amount_minor"), rs.getString("merchant_name"), rs.getString("mcc"),
				AuthorizationStatus.valueOf(rs.getString("status")),
				(reason != null) ? DeclineReason.valueOf(reason) : null, rs.getObject("created_at", OffsetDateTime.class),
				rs.getObject("updated_at", OffsetDateTime.class));
	}

}
