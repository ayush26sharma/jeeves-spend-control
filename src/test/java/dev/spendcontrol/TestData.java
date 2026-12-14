package dev.spendcontrol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import dev.spendcontrol.authorization.SwipeRequest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Creates fresh rows for each test and reads back the numbers tests assert on. */
public class TestData {

	private final JdbcClient jdbc;

	private final DataSource dataSource;

	public TestData(JdbcClient jdbc, DataSource dataSource) {
		this.jdbc = jdbc;
		this.dataSource = dataSource;
	}

	/** A transaction on its own connection; the caller commits or rolls it back. */
	public Connection openTransaction() throws SQLException {
		Connection connection = dataSource.getConnection();
		connection.setAutoCommit(false);
		return connection;
	}

	/** How many database sessions are inside pg_sleep right now. */
	public int sleepingSessions() {
		return jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'PgSleep'")
			.query(Integer.class)
			.single();
	}

	/** Locks one row from a separate connection until the caller rolls that connection back. */
	public Connection holdRow(String table, long id) throws SQLException {
		Connection connection = openTransaction();
		try (PreparedStatement lock = connection.prepareStatement("SELECT 1 FROM " + table + " WHERE id = ? FOR UPDATE")) {
			lock.setLong(1, id);
			lock.execute();
		}
		return connection;
	}

	/** How many database sessions are waiting for a lock right now. */
	public int lockWaiters() {
		return jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
			.query(Integer.class)
			.single();
	}

	public long team(long budgetMinor) {
		return jdbc.sql("""
				INSERT INTO teams (name, budget_minor, available_minor)
				VALUES ('Test team', :budget, :budget)
				RETURNING id""")
			.param("budget", budgetMinor)
			.query(Long.class)
			.single();
	}

	public long card(long teamId) {
		return card(teamId, "ACTIVE", 500_000);
	}

	public long card(long teamId, String status, long txnLimitMinor) {
		return jdbc.sql("""
				INSERT INTO cards (team_id, holder_name, status, txn_limit_minor)
				VALUES (:teamId, 'Test holder', :status, :limit)
				RETURNING id""")
			.param("teamId", teamId)
			.param("status", status)
			.param("limit", txnLimitMinor)
			.query(Long.class)
			.single();
	}

	public List<Long> cards(long teamId, int count) {
		return IntStream.range(0, count).mapToObj(i -> card(teamId)).toList();
	}

	/** Stores {@code count} declined attempts on a card, as if they were made {@code secondsAgo} seconds ago. */
	public void pastAttempts(long cardId, int count, int secondsAgo) {
		for (int i = 0; i < count; i++) {
			jdbc.sql("""
					INSERT INTO authorizations (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc,
					  status, decline_reason, created_at, updated_at)
					SELECT :id, c.id, c.team_id, 1000, 'Test Merchant', '5734', 'DECLINED', 'CATEGORY_BLOCKED',
					  now() - interval '1 second' * :ago, now() - interval '1 second' * :ago
					FROM cards c WHERE c.id = :cardId""")
				.param("id", UUID.randomUUID().toString())
				.param("ago", secondsAgo)
				.param("cardId", cardId)
				.update();
		}
	}

	public String cardStatus(long cardId) {
		return jdbc.sql("SELECT status FROM cards WHERE id = :id").param("id", cardId).query(String.class).single();
	}

	public void blockCategory(long teamId, String mcc) {
		jdbc.sql("INSERT INTO blocked_categories (team_id, mcc) VALUES (:teamId, :mcc)")
			.param("teamId", teamId)
			.param("mcc", mcc)
			.update();
	}

	public long available(long teamId) {
		return jdbc.sql("SELECT available_minor FROM teams WHERE id = :id")
			.param("id", teamId)
			.query(Long.class)
			.single();
	}

	/** A swipe with a fresh networkAuthId, merchant category 5734 (computer software). */
	public static SwipeRequest swipe(long cardId, long amountMinor) {
		return new SwipeRequest(UUID.randomUUID().toString(), cardId, amountMinor, "Test Merchant", "5734");
	}

	/** The JSON body the network would POST for this swipe. */
	public static String json(SwipeRequest swipe) {
		return """
				{"networkAuthId": "%s", "cardId": %d, "amountMinor": %d, "merchantName": "%s", "mcc": "%s"}"""
			.formatted(swipe.networkAuthId(), swipe.cardId(), swipe.amountMinor(), swipe.merchantName(), swipe.mcc());
	}

	public int storedRows(String networkAuthId) {
		return jdbc.sql("SELECT count(*) FROM authorizations WHERE network_auth_id = :id")
			.param("id", networkAuthId)
			.query(Integer.class)
			.single();
	}

	/** Types of the alerts raised for this team, in the order they were recorded. */
	public List<String> alertTypes(long teamId) {
		return jdbc.sql("SELECT type FROM alerts WHERE (payload ->> 'teamId')::bigint = :teamId ORDER BY id")
			.param("teamId", teamId)
			.query(String.class)
			.list();
	}

	public long approvedTotal(long teamId) {
		return jdbc.sql("""
				SELECT coalesce(sum(amount_minor), 0) FROM authorizations
				WHERE team_id = :id AND status = 'APPROVED'""")
			.param("id", teamId)
			.query(Long.class)
			.single();
	}

}
