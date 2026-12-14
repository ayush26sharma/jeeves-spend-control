-- The outbox. An alert row is written in the same transaction as the swipe that caused it, so it exists exactly
-- when the swipe committed. The unique event_key makes "at most once per event" a guarantee of the schema.
CREATE TABLE alerts (
  id              bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  event_key       text        NOT NULL UNIQUE,
  type            text        NOT NULL,
  payload         jsonb       NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  attempts        int         NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  delivered_at    timestamptz,
  last_error      text
);
