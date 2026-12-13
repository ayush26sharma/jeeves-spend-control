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

	static Card toCard(ResultSet rs, int rowNum) throws SQLException {
		return new Card(rs.getLong("id"), rs.getLong("team_id"), rs.getString("holder_name"),
				CardStatus.valueOf(rs.getString("status")), rs.getLong("txn_limit_minor"));
	}

}
