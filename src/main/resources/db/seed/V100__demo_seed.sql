-- Demo data, loaded only by Docker Compose (it adds db/seed to SPRING_FLYWAY_LOCATIONS). Amounts are in paise.

INSERT INTO teams (id, name, budget_minor, available_minor) VALUES
  (1, 'Marketing',   1000000,   1000000),    -- ₹10,000: the budget-burst demo
  (2, 'Engineering', 5000000,   5000000),    -- ₹50,000: owns the card-testing demo card
  (3, 'Load test',   100000000, 100000000);  -- ₹10,00,000: the throughput run

-- Team 1: cards 1–50 for the 50-swipe burst, one swipe per card.
INSERT INTO cards (id, team_id, holder_name, status, txn_limit_minor)
SELECT g, 1, 'Marketing employee ' || g, 'ACTIVE', 500000 FROM generate_series(1, 50) AS g;

INSERT INTO cards (id, team_id, holder_name, status, txn_limit_minor) VALUES
  (51, 1, 'Frozen card holder',  'FROZEN', 500000),
  (52, 2, 'Card-testing target', 'ACTIVE', 500000);

-- Team 3: cards 1001–3000, so the throughput run sends one swipe per card and never trips the velocity limit.
INSERT INTO cards (id, team_id, holder_name, status, txn_limit_minor)
SELECT g, 3, 'Load test card ' || g, 'ACTIVE', 500000 FROM generate_series(1001, 3000) AS g;

INSERT INTO blocked_categories (team_id, mcc) VALUES (1, '7995');  -- betting and gambling

-- The ids above were explicit: move the identity sequences past them.
SELECT setval(pg_get_serial_sequence('teams', 'id'), (SELECT max(id) FROM teams));
SELECT setval(pg_get_serial_sequence('cards', 'id'), (SELECT max(id) FROM cards));
