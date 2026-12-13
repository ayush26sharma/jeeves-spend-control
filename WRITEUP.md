# Card spend-control engine: write-up

## Problem

Card networks give the issuer about two seconds to approve or decline each swipe against company spend rules.
The hard part is concurrency: many cards share one team budget, networks retry, fraudsters test stolen cards
with tiny charges, and finance needs alerts never missed or duplicated.

Spend controls are Jeeves' core product, and real-time approve/decline was my work in Jupiter's Risk Tech team.

## Approach

One Postgres transaction per swipe:
- **Budget.** One conditional `UPDATE … WHERE available_minor >= :amount`. The row lock serializes concurrent swipes, and a `CHECK` constraint backs it up. 50 simultaneous ₹1,000 swipes on ₹10,000 approve exactly 10; a naive read-then-write approves all 50.
- **Retries.** Rows are keyed by the network's id and inserted last, so a racing duplicate rolls back and answers from the stored row.
- **Errors.** Any failure rolls back and is answered from the stored row, or as an explicit `DECLINED SYSTEM_ERROR`.
- **Card testing.** Lock the card row first (no deadlocks) and count its attempts in 60 s: 6–9 are declined, the 10th freezes it.
- **Alerts.** An outbox row with a unique key, written in the swipe's transaction. A sender posts it with an `Idempotency-Key` and retries with backoff.

35 tests run on real Postgres, including a forced race, a 300-operation mixed load and a deadline test.

## Trade-offs

- **Throughput.** The row lock caps one budget at 1,023 swipes/s (Apple M5, 16 GB, Docker Desktop); teams don't contend. Hotter budgets need a Redis check-and-decrement (two sources of truth) or one writer per budget (more infrastructure).
- **Deadline.** 250 ms per connection wait, 300 ms per lock wait, 1 s per transaction: a swipe stuck on locks is answered in under 0.7 s, though a fully stalled database can delay it. Spring enforces transaction timeouts per statement, in whole seconds; without the lock cap, a two-lock wait took 1.63 s.
- **Velocity limits** can block legitimate bursts (subscription renewals), so they're configuration.
- **Delivery** is at least once, deduplicated by the receiver, with no message broker.
- **Java,** not the listed Go, Python or TypeScript: the brief said to use what I work best in.

## How I used AI tools

Built with Claude Code; I made the decisions and checked results.
- It drafted the spec; adversarial reviews (devil's-advocate, naysayer) found gaps, since fixed.
- Checking real jars, not memory, caught Spring's whole-second timeouts and Jackson 3 truncating 10.5 to 10. Both have tests.
- Every task started with a failing test; two that passed too early (a non-racing duplicate test, a 404 on an unmapped path) were fixed, and mutation checks confirmed the guards.
- Fresh-context code reviews found a reversal race answering 200 without releasing money; a test now forces it with a database trigger.
- A plan review caught a 10 s JVM DNS cache that would have broken the alert demo.

## Next steps

- Capture/settlement, partial reversals, and hold expiry (the backstop for holds left by unknown commits).
- Stand-in approvals, which need budgets that can go negative.
- If the network loses our answer, we assume it declines and sends a reversal.
- Early reversals, per-card monthly limits, monthly resets, ISO 8583 and API auth.
- Several alert senders, claiming rows with `FOR UPDATE SKIP LOCKED`.
