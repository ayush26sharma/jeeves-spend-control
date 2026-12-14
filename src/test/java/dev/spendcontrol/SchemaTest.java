package dev.spendcontrol;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** The schema is a safety net of its own: it refuses overspending and non-positive amounts whatever the code does. */
class SchemaTest extends IntegrationTest {

	@Test
	void availableCannotGoBelowZero() {
		long team = data.team(1_000_000);

		assertThatThrownBy(() -> jdbc.sql("UPDATE teams SET available_minor = -1 WHERE id = :id")
			.param("id", team)
			.update()).isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void availableCannotExceedBudget() {
		long team = data.team(1_000_000);

		assertThatThrownBy(() -> jdbc.sql("UPDATE teams SET available_minor = budget_minor + 1 WHERE id = :id")
			.param("id", team)
			.update()).isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void amountMustBePositive() {
		long team = data.team(1_000_000);
		long card = data.card(team);

		assertThatThrownBy(() -> jdbc.sql("""
				INSERT INTO authorizations (network_auth_id, card_id, team_id, amount_minor, merchant_name, mcc, status)
				VALUES ('schema-test', :card, :team, 0, 'Test Merchant', '5734', 'DECLINED')""")
			.param("card", card)
			.param("team", team)
			.update()).isInstanceOf(DataIntegrityViolationException.class);
	}

}
