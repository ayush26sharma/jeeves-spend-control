-- Puts the demo back to the seed state. Run by the console's Reset, in one transaction.
TRUNCATE alerts, authorizations RESTART IDENTITY;
UPDATE teams SET available_minor = budget_minor;
UPDATE cards SET status = CASE WHEN id IN (51, 75) THEN 'FROZEN' ELSE 'ACTIVE' END, velocity_since = NULL;
