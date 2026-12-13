# Card spend-control engine: write-up

## Problem

Card networks give the issuer about two seconds to approve or decline each swipe against company spend rules.
The hard part is concurrency: many cards share one team budget, networks retry, fraudsters test stolen cards
with bursts of tiny charges, and finance needs alerts with none missed or duplicated.

Spend controls are Jeeves' core product, and real-time approve/decline was my work in Jupiter's Risk Tech team.

## Approach

One Postgres transaction per swipe:
- **Budget.** One conditional `UPDATE … WHERE available_minor >= :amount`. The row lock serializes concurrent swipes, and a `CHECK` constraint backs it up. 50 simultaneous ₹1,000 swipes on ₹10,000 approve exactly 10; a naive read-then-write approves all 50.
- **Retries.** Rows are keyed by the network's id and inserted last, so a racing duplicate rolls back and answers from the stored row.
- **Errors.** Any failure rolls back and is answered from the stored row, or as an explicit `DECLINED SYSTEM_ERROR`.
- **Card testing.** Lock the card row before the team row (no deadlocks) and count its attempts in 60 s. Attempts 6–9 are declined; the 10th freezes the card.
- **Alerts.** An outbox row with a unique key, written in the swipe's transaction. A sender posts it with an `Idempotency-Key` and backs off.

34 tests run on real Postgres, including a forced race, a 300-operation mixed load and a deadline test.

## Trade-offs

- **Throughput.** The row lock caps one budget at 1,023 swipes/s (Apple M5, 16 GB, Docker Desktop); teams don't contend. Hotter budgets need a Redis check-and-decrement (a second source of truth) or one writer per budget (more infrastructure).
- **Deadline.** 250 ms for a connection, 300 ms per lock wait, 1 s per transaction: answered within about 1.5 s. Spring applies transaction timeouts per statement, in whole seconds; without the lock cap, a swipe waiting on two locks took 1.63 s.
- **Velocity limits** can block legitimate bursts, such as subscription renewals, so they are configuration.
- **Delivery** is at least once, deduplicated by the receiver, with no message broker.
- **Java,** not the listed Go, Python or TypeScript: the brief said to use what I work best in.

## How I used AI tools

I built this with Claude Code. I made the decisions and checked the results.
- It drafted the spec. Two adversarial review rounds (devil's-advocate and naysayer) found gaps, which were fixed.
- Checking the real jars, not memory, caught Spring's whole-second timeouts and Jackson 3 truncating 10.5 to 10. Both now have tests.
- Every task started with a failing test. Two tests passed before their code existed and were fixed: a duplicate test that wasn't racing, and a 404 on an unmapped path. Mutation checks confirmed the guards matter.
- A plan review caught a 10 s JVM DNS cache that would have broken the on-camera alert demo.

## Next steps

- Capture and settlement, partial reversals, and hold expiry, the backstop for holds left by an unknown commit outcome.
- Stand-in approvals, which need budgets that can go negative.
- If the network loses our answer, we assume it declines and sends a reversal.
- Early reversals, per-card monthly limits, monthly resets, ISO 8583 and API auth.
- Several alert senders, claiming rows with `FOR UPDATE SKIP LOCKED`.
