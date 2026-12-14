# Card spend-control engine

Approves or declines corporate-card swipes in real time against team budgets that many cards share. Swipes on
one budget can arrive at the same moment, and the card network retries. The engine guarantees three things:
- it never approves more than the budget
- it stops card testing
- it raises each budget alert exactly once

Java 21 · Spring Boot 4.2 · PostgreSQL 17 · plain SQL through `JdbcClient` · Flyway · Testcontainers

## Run it

| What | Command |
|---|---|
| The live demo console | `docker compose up --build`, then open `http://localhost:3000` |
| The three demos and a throughput run, on a fresh stack | `./scripts/demo.sh` (`PAUSE=1 ./scripts/demo.sh` steps through) |
| Just the stack: Postgres, the app on :8080, an alert receiver | `docker compose up --build` |
| All tests, against real Postgres in Docker | `./mvnw test` |

You need Docker and JDK 21. To reset the demo data, run `docker compose down -v`.

## Demo console

`http://localhost:3000` opens an interactive console (`0 Story`, six live stages and `7 Architecture`, keyboard `←`/`→` or `0`–`7`, `Enter` to run, `R` to reset):
1. **Budget race** — 50 simultaneous ₹1,000 swipes against Team 1's ₹10,000 budget (`10` approved, `40` `BUDGET_EXCEEDED`, `₹0` left).
2. **Retry storm** — 10 parallel copies of one `networkAuthId` (`1` stored row, charged once), plus `409` when reused with ₹9,000.
3. **Card testing** — 30 simultaneous ₹10 probes on Card 52 (`5` approved, `4` `VELOCITY_LIMIT`, `1` `VELOCITY_FREEZE`, `20` `CARD_FROZEN`), admin unfreeze, and recovery swipe.
4. **Webhook outage** — flip the webhook receiver off (`503`), watch `BUDGET_80` and `BUDGET_100` retry in the outbox, then flip it on for single-delivery recovery.
5. **Swipe terminal** — one-click policy presets (approved, blocked MCC, over-limit, frozen card, unknown card) with idempotent `Reverse` (`409` on declines).
6. **Throughput** — 2,000 swipes (50 in flight) through one contended team row, rendered live on a 40×50 canvas wall.
7. **Architecture** — where each guarantee is enforced: stateless app instances, the Postgres row, constraint or key behind each one, and the per-team throughput trade-off.

**Reset** restores the seed balances/cards, clears stored authorizations and alerts in one SQL transaction, and switches the webhook receiver back on while clearing its `Idempotency-Key` memory. The console lives in [`demo/`](demo/) outside the service: it talks to the unchanged public API on `:8080` (plus the demo database reset), and [`demo/smoke.sh`](demo/smoke.sh) runs the live end-to-end checks.

## API

| Endpoint | Answer |
|---|---|
| `POST /authorizations` `{networkAuthId, cardId, amountMinor, merchantName, mcc}` | `200 {networkAuthId, decision, reason}`. Also `400` for bad input, and `409` for a reused `networkAuthId` with different details. |
| `POST /authorizations/{networkAuthId}/reverse` | `200` with the authorization. It is safe to repeat. A decline gives `409`. |
| `GET /authorizations/{networkAuthId}` | The stored authorization, with its current status. |
| `GET /teams/{id}` | `{id, name, budgetMinor, availableMinor, heldMinor}`, all read in one SQL statement. |
| `POST /cards/{id}/unfreeze` | `200` with the card. |
| `GET /alerts` | Each alert, with its failed attempts, last error and delivery time. |

Amounts are whole paise: `100000` is ₹1,000. Unknown ids get `404`, and errors use RFC 9457 problem bodies.

These examples use the seed data on a fresh stack:
- **Team 1** has a ₹10,000 budget and cards 1–50. Card 51 is frozen, and merchant category 7995 is blocked.
- **Card 52** is the one the card-testing demo freezes.

```bash
swipe() { curl -s -X POST localhost:8080/authorizations -H 'Content-Type: application/json' -d "$1"; echo; }

swipe '{"networkAuthId":"net-1","cardId":1,"amountMinor":50000,"merchantName":"Cafe","mcc":"5814"}'
# {"networkAuthId":"net-1","decision":"APPROVED","reason":null}     send it again: same answer, charged once

swipe '{"networkAuthId":"net-1","cardId":1,"amountMinor":90000,"merchantName":"Cafe","mcc":"5814"}'
# 409: net-1 was already used for a different swipe

swipe '{"networkAuthId":"net-2","cardId":51,"amountMinor":50000,"merchantName":"Cafe","mcc":"5814"}'
# {"networkAuthId":"net-2","decision":"DECLINED","reason":"CARD_FROZEN"}

swipe '{"networkAuthId":"net-3","cardId":2,"amountMinor":50000,"merchantName":"Casino","mcc":"7995"}'
# {"networkAuthId":"net-3","decision":"DECLINED","reason":"CATEGORY_BLOCKED"}

swipe '{"networkAuthId":"net-4","cardId":3,"amountMinor":600000,"merchantName":"Laptop store","mcc":"5732"}'
# {"networkAuthId":"net-4","decision":"DECLINED","reason":"OVER_TRANSACTION_LIMIT"}    the card limit is ₹5,000

curl -s -X POST localhost:8080/authorizations/net-1/reverse   # status REVERSED, the ₹500 goes back to the team
curl -s localhost:8080/teams/1                                # {"id":1,"name":"Marketing","budgetMinor":1000000,"availableMinor":1000000,"heldMinor":0}
curl -s -X POST localhost:8080/cards/52/unfreeze              # after the demo froze it: status ACTIVE again
curl -s localhost:8080/alerts
```

## How it works

The full design and its reasoning are in
[`docs/superpowers/specs/2026-12-13-spend-control-design.md`](docs/superpowers/specs/2026-12-13-spend-control-design.md).

- **No overspending.** Each swipe is one transaction that checks and deducts the budget in a single statement:
  `UPDATE teams SET available_minor = available_minor - :amount WHERE id = :teamId AND available_minor >= :amount`.
  - Postgres locks the team row, so swipes on that team take turns, and each one re-checks the latest balance.
  - A `CHECK (available_minor BETWEEN 0 AND budget_minor)` in the schema backs this up.
- **Safe retries.** The authorization row is keyed by the network's id and inserted last.
  - A copy that races its original fails at that insert, and its whole transaction rolls back, money included.
  - It then answers from the stored row. A replay of a stored swipe always gets the original decision.
- **One error rule, inside the deadline.** Any failure rolls back and is caught outside the transaction.
  - The answer then comes from the stored row if there is one. Otherwise it is an explicit `DECLINED SYSTEM_ERROR`, because a network that gets no answer may approve the swipe itself.
  - Waits are capped: 250 ms for a connection, 300 ms per row lock (Postgres `lock_timeout`), and 1 s for the transaction. A swipe stuck behind held rows is answered `SYSTEM_ERROR` in 0.3–0.6 s (test 8).
  - A database that stops responding altogether can still delay an answer, because the fallback lookup and the commit have no timeout of their own.
- **Card testing.** A swipe locks its card row before its team row, always, so swipes can't deadlock each other.
  - With the card locked, counting the card's attempts in the last 60 s is exact.
  - Attempts 6–9 are declined. The 10th freezes the card and raises an alert.
  - An unfreeze restarts the count.
- **Alerts exactly once.** The swipe that crosses 80% or 100% of the budget writes the alert in its own transaction, to an outbox table with a unique event key.
  - A scheduled sender posts each alert with an `Idempotency-Key`. On failure it retries after 1 s, 2 s, 4 s and so on, up to 60 s, with no transaction open during the HTTP call. The demo's `local` profile caps the wait at 1 s, so attempts climb about once a second on camera.
  - Delivery is at least once, and the receiver's dedupe makes it effectively once.

**Measured:** 1,600–2,000 swipes/s through a single team row (2,000 swipes, 50 in flight), on an otherwise idle
Apple M5 with 16 GB RAM running Docker Desktop. That is this design's per-team ceiling; different teams don't
contend. Other heavy Docker work on the same machine brought it down to about 1,000.

## Tests

| Spec test | What it proves | Class |
|---|---|---|
| 1 | 50 × ₹1,000 at once on ₹10,000 → exactly 10 approved, ₹0 left | `BudgetRaceTest` |
| 6 | The naive read-then-write approves all 50 (test code only) | `BudgetRaceTest` |
| 2 | 10 parallel copies of one swipe → one row, charged once, alerted once | `DuplicateSwipeTest` |
| 3 | 409 on a reused id with a different amount, card or category; 400 on amounts ≤ 0 or `10.5`, a malformed id, and bad fields | `SwipeApiTest` |
| 4 | Frozen card, blocked category, over-limit, unknown card | `PolicyDeclineTest` |
| 5 | Reversal restores the budget, is idempotent, keeps replays APPROVED | `ReversalTest` |
| 7 | Swipes, retries and reversals in parallel: `budget − available = held` in every snapshot | `MixedLoadTest` |
| 8 | Production settings: a swipe stuck on held rows is answered `SYSTEM_ERROR` in < 1.5 s | `DeadlineTest` |
| 9 | 30 swipes on one card → 5 / 4 / 1 / 20, one card-frozen alert, unfreeze works. Only the last 60 s count, and an unfreeze resets the count correctly even while swipes still hold the card. | `CardTestingTest` |
| 10 | One 80% and one 100% alert per budget, even after re-crossing | `BudgetAlertsTest`, `BudgetThresholdsTest` |
| 11 | Alerts retry while the receiver fails, then arrive once with the expected payload | `AlertDeliveryTest`, `AlertBackoffTest` |

`SchemaTest` checks the schema's own guards. All 39 tests (33 against real Postgres, 6 plain unit tests) run in
about 15 s.

## More

- [`WRITEUP.md`](WRITEUP.md) is the one-page write-up: problem, approach, trade-offs, AI tool use, next steps.
- [`docs/ai-notes.md`](docs/ai-notes.md) is the log of how AI tools were used, kept while building.
- [`docs/superpowers/plans/2026-12-13-spend-control.md`](docs/superpowers/plans/2026-12-13-spend-control.md) is the build plan.
