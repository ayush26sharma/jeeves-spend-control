package dev.spendcontrol.card;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CardRepository {

	private final JdbcClient jdbc;

	public CardRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Locks the card row until the swipe's transaction ends, so one card's swipes take turns. */
	public Optional<Card> lockForSwipe(long cardId) {
		return jdbc.sql("SELECT id, team_id, holder_name, status, txn_limit_minor FROM cards WHERE id = :id FOR UPDATE")
			.param("id", cardId)
			.query(CardRepository::toCard)
			.optional();
	}

	public void freeze(long cardId) {
		jdbc.sql("UPDATE cards SET status = 'FROZEN' WHERE id = :id").param("id", cardId).update();
	}

	/**
	 * Back to ACTIVE, and the attempts that froze the card stop counting. The subquery takes the card's lock first,
	 * so the time is read after any swipes still holding the card have finished. A plain UPDATE would compute it
	 * before waiting for the lock, and those swipes would count against the reactivated card.
	 */
	public Optional<Card> unfreeze(long cardId) {
		return jdbc.sql("""
				UPDATE cards c SET status = 'ACTIVE', velocity_since = clock_timestamp()
				FROM (SELECT id FROM cards WHERE id = :id FOR UPDATE) locked
				WHERE c.id = locked.id
				RETURNING c.id, c.team_id, c.holder_name, c.status, c.txn_limit_minor""")
			.param("id", cardId)
			.query(CardRepository::toCard)
			.optional();
	}

	static Card toCard(ResultSet rs, int rowNum) throws SQLException {
		return new Card(rs.getLong("id"), rs.getLong("team_id"), rs.getString("holder_name"),
				CardStatus.valueOf(rs.getString("status")), rs.getLong("txn_limit_minor"));
	}

}
