-- Card-testing defense. An unfreeze sets velocity_since, so attempts before it stop counting.
ALTER TABLE cards ADD COLUMN velocity_since timestamptz;

-- Counting one card's recent attempts on every swipe.
CREATE INDEX authorizations_card_recent ON authorizations (card_id, created_at);
