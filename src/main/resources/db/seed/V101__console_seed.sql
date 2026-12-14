-- Additional demo data for the web console (demo/), loaded only by Docker Compose. Amounts are in paise.

INSERT INTO teams (id, name, budget_minor, available_minor) VALUES
  (4, 'Sales',      2000000,  2000000),   -- ₹20,000: the webhook-outage stage
  (5, 'Operations', 10000000, 10000000);  -- ₹1,00,000: the retry-storm and swipe-terminal stages

-- Team 4: cards 61–70 for the 10-swipe webhook-outage burst, one swipe per card.
INSERT INTO cards (id, team_id, holder_name, status, txn_limit_minor)
SELECT g, 4, 'Sales employee ' || g, 'ACTIVE', 500000 FROM generate_series(61, 70) AS g;

-- Team 5: cards 71–75 for retry storm and preset swipe terminal checks.
INSERT INTO cards (id, team_id, holder_name, status, txn_limit_minor) VALUES
  (71, 5, 'Retry demo card', 'ACTIVE', 500000),
  (72, 5, 'Cafe regular',    'ACTIVE', 500000),
  (73, 5, 'Casino visitor',  'ACTIVE', 500000),
  (74, 5, 'Laptop buyer',    'ACTIVE', 500000),
  (75, 5, 'Frozen ops card', 'FROZEN', 500000);

INSERT INTO blocked_categories (team_id, mcc) VALUES (5, '7995');  -- betting and gambling

-- The ids above were explicit: move the identity sequences past them.
SELECT setval(pg_get_serial_sequence('teams', 'id'), (SELECT max(id) FROM teams));
SELECT setval(pg_get_serial_sequence('cards', 'id'), (SELECT max(id) FROM cards));
