# Card Spend-Control Engine — Design

Date: 2026-12-13 · Author: Ayush Sharma · Status: approved; build plan in `docs/superpowers/plans/2026-12-13-spend-control.md`

## 1. What and why

This is the submission for Jeeves' Stage 2 Vibe Coding Challenge (Senior Backend Engineer). It is due
**Tue 15 Dec 2026, ~04:57 IST**. Along with the code it needs a README, a ~5-minute camera + screen video
and a one-page write-up.

**The problem.** When an employee swipes a company card, the card network asks the issuer to approve
or decline, and the answer has to follow the company's spend rules. Checking the rules for one swipe
is easy. The hard part is that many cards share one team budget. If two swipes arrive at the same
moment against the last ₹1,000, only one may be approved. Getting this wrong means the company spends
money nobody authorised.

The engine also has to stop **card testing**, where fraudsters check stolen card numbers with a burst
of small charges. And the finance admin needs **alerts** when a team is running out of budget, without
missing any and without duplicates.

**Why this problem.** Corporate cards and spend controls are Jeeves' core product. Real-time
approve/decline decisions and fraud controls are also what Ayush worked on in Jupiter Money's Risk
Tech team.

**Done looks like.** One command starts the service, and three demos run against it:
1. **Budget burst.** 50 employees swipe ₹1,000 at the same moment against a ₹10,000 team budget.
   Exactly 10 are approved, the budget ends at exactly ₹0, and `budget − available = total approved`.
   A naive version, run under the same load, is shown approving far more.
2. **Card-testing burst.** 30 simultaneous ₹10 swipes on one card. Exactly 5 get through, and the card
   freezes itself at the 10th attempt.
3. **Alerts.** The budget burst produces exactly one 80% alert and one 100% alert. With the alert
   receiver stopped, alerts wait and retry, and each arrives once when it comes back.

## 2. Scope

**In**
- Approve or decline a swipe, with a reason, within a deadline.
- Spend rules: the card is not frozen, the merchant category is not blocked for the team, the amount
  is within the card's per-transaction limit, and there is enough left in the team budget.
- Card-testing defense: a limit on attempts per card per minute, with an automatic freeze and an
  admin unfreeze.
- Budget alerts at 80% and 100% spent, plus an alert when a card is frozen, delivered by webhook.
- An approved swipe puts a hold on the team budget. A reversal from the network releases the hold.
- Safe retries: the network may send the same request more than once, and it takes effect once.
- Proof under concurrency, through automated tests and a demo script.

**Out** (listed as next steps in the write-up)
- Capture/settlement for a different final amount (tips, hotels), partial reversals, hold expiry.
- Approvals the network makes on our behalf when we don't answer in time ("stand-in"). Recording
  them would need budgets that can go below zero, which this design forbids.
- A reversal that arrives before its own authorization.
- Per-card monthly limits. These use the same pattern: a second conditional update, card row before team row.
- Monthly budget resets, real network message formats (ISO 8583), API auth, UI, deployment.

**Must never happen**
- Approved holds adding up to more than a team's budget, under any mix of concurrency, retries
  and reversals.
- An APPROVED answer for a swipe whose transaction failed.
- More attempts getting through on one card than the velocity limit allows, however they are timed.
- A missed alert, or the same alert raised twice.

## 3. Constraints
- Java 21, Spring Boot, PostgreSQL, Maven wrapper. Java is Ayush's strongest stack. The job ad lists
  Go, Python and Node/TypeScript, but the Stage 2 brief says to use whatever you work best in. The
  write-up says this in one line.
- Runs locally. Not deployed.
- Toolchain: step 0 passed on 13 Dec in ~12 minutes. JDK 21 and Docker Desktop are installed, and
  Testcontainers starts Postgres with no extra setup.
- Build order: the core, then card-testing defense, then alerts. Each is finished and tested before
  the next starts.
- Repo: `~/jeeves-spend-control`, pushed to GitHub for the submission.
- About 1.5 days, including the README, write-up and video. If time runs short, alert delivery is cut
  first. The plan sets the clock checkpoints.

## 4. Approach (decided: A)

| | How budget safety works | Trade-off |
|---|---|---|
| **A ✅** | Postgres only. Check and deduct in one conditional `UPDATE` inside the swipe's transaction. | Simple and correct by construction. Swipes on the same team take turns on its row, which caps throughput per team. The demo script measures that cap, and the number goes in the write-up. |
| B | Redis does an atomic check-and-decrement, and Postgres is written afterwards. | Higher throughput on a very busy budget, but two sources of truth that have to be reconciled. |
| C | One worker per budget (a Kafka partition or an actor). | No lock waits, but a lot more infrastructure. |

A is what gets built. B and C go in the write-up as what to do if the measured cap is too low.

Within A, a conditional `UPDATE` beats `SELECT … FOR UPDATE` followed by a check in Java. It is one
statement instead of lock, read, check and write, so the row stays locked for less time and there's
less code to get wrong.

## 5. Design

### Data (amounts are whole paise)
- `teams(id, name, budget_minor, available_minor)`, with
  `CHECK (available_minor BETWEEN 0 AND budget_minor)` as a safety net in the schema itself.
- `cards(id, team_id, holder_name, status ACTIVE|FROZEN, txn_limit_minor, velocity_since)`.
  `velocity_since` is set on unfreeze, so attempts before it stop counting.
- `blocked_categories(team_id, mcc)`, primary key on both columns.
- `authorizations(network_auth_id PRIMARY KEY, card_id, team_id, amount_minor CHECK (amount_minor > 0),
  merchant_name, mcc, status APPROVED|DECLINED|REVERSED, decline_reason, created_at, updated_at)`,
  indexed on `(card_id, created_at)` for the velocity count. The network's own ID is the key, so
  retries and reversals from the network find the row directly. `team_id` is copied from the card so
  a reversal always returns money to the budget it came from.
- `alerts(id, event_key UNIQUE, type, payload, created_at, attempts, next_attempt_at, delivered_at,
  last_error)`. This is the outbox: an alert row is written in the same transaction as the swipe
  that caused it.

### Authorize a swipe (one transaction)
Input is validated first: missing fields or `amountMinor ≤ 0` → 400.

1. If `network_auth_id` already exists and has the same card, amount and category, return its
   original decision. If any of those differ, return 409.
2. Lock the card: `SELECT … FROM cards WHERE id = :cardId FOR UPDATE`. Unknown card → DECLINED
   `UNKNOWN_CARD` (answered, not stored).
3. Frozen → `CARD_FROZEN`.
4. Velocity check (next section): over the limit → `VELOCITY_LIMIT`, or freeze the card →
   `VELOCITY_FREEZE`.
5. Blocked category → `CATEGORY_BLOCKED`. Amount over the card's limit → `OVER_TRANSACTION_LIMIT`.
6. If the rules pass, reserve the money:
   ```sql
   UPDATE teams SET available_minor = available_minor - :amount
   WHERE id = :teamId AND available_minor >= :amount
   RETURNING budget_minor, available_minor
   ```
   1 row updated → APPROVED, and raise any budget alert this swipe crossed (see "Budget alerts").
   0 rows → DECLINED `BUDGET_EXCEEDED`.
7. Insert the authorization row, approved or declined, and commit.

A swipe always locks its card before its team. Nothing locks a team and then a card, so two swipes
can never deadlock each other.

**Why it can't overspend.** The check and the deduction are the same statement. Postgres locks the
team row, so concurrent swipes on that team take turns. After waiting, each one re-checks
`available_minor >= :amount` against the latest value. Postgres' default isolation level is enough.
Every change to `available_minor` happens in the same transaction as the authorization row that
justifies it, so `budget − available` always equals the sum of APPROVED amounts.

**Why retries are safe.** The authorization row is inserted last, keyed by `network_auth_id`. If two
copies of the same request race, the second insert fails and its whole transaction rolls back,
including any money it reserved and any alert it raised. It then answers from the first copy's
stored row (see "On any error" below).

### Card-testing defense
- **Rule.** Count this card's stored attempts (approved or declined) in the last 60 s, and since its
  `velocity_since`, including this one. Attempts 1–5 go on to the other rules. Attempts 6–9 →
  DECLINED `VELOCITY_LIMIT`. Attempt 10 → set the card to FROZEN, decline `VELOCITY_FREEZE`, and raise
  a card-frozen alert, all in the same transaction. After that, the frozen-card rule declines everything.
- **Why the count is exact.** Step 2 locks the card row, so one card's swipes take turns. Each sees
  the attempts committed before it, and a burst can't slip extra swipes past the limit. Other cards
  are not affected. An attempt's `created_at` is the clock time of its insert, which runs under the
  card lock. It is not `now()`, the transaction's start. So a swipe that began before an unfreeze but
  reached the card after it still counts.
- **Attempts, not approvals.** Card testing is mostly declined swipes, so declines count too. Replays
  of the same `networkAuthId` return at step 1 and don't count.
- **Unfreeze.** `POST /cards/{id}/unfreeze` sets the card back to ACTIVE and sets `velocity_since`
  to the clock time once it holds the card's lock. The burst that froze the card no longer counts,
  including swipes still holding the card when the unfreeze arrived.
- Limits are configuration (`spend.velocity.max-attempts=5`, `freeze-at=10`, `window=60s`). The
  write-up covers the trade-off: tighter limits catch attacks sooner but also block legitimate bursts,
  such as several subscription renewals at once.

### Budget alerts
- **Detection.** The reserve statement in step 6 returns the new `available_minor`. The amount before
  this swipe is that plus the swipe's amount. The swipe crosses a threshold t (80 or 100) when spent
  before × 100 < t × budget ≤ spent after × 100, using whole-number arithmetic. Swipes on a team take
  turns on its row, so their before/after ranges follow one another without gaps or overlaps, and
  exactly one swipe crosses each line. 100% means the budget is fully used (₹0 left).
- **Recording.** The crossing swipe inserts an alert row with `event_key = 'BUDGET_80:<teamId>'` (or
  `BUDGET_100`), using `ON CONFLICT DO NOTHING`. The row commits only if the swipe commits. The unique
  key makes "at most once per threshold" a guarantee of the schema: if a reversal pushes spend back
  under 80% and it crosses again, no second alert is raised. A freeze uses
  `CARD_FROZEN:<networkAuthId>`.
- **Delivery.** A scheduled sender runs every second. It reads due alerts (`delivered_at IS NULL AND
  next_attempt_at <= now()`), posts each to the configured webhook URL with a 2 s timeout, and sends
  the `event_key` as an `Idempotency-Key` header.
  - Success: set `delivered_at`.
  - Failure: increase `attempts`, record `last_error`, and wait 1 s, 2 s, 4 s and so on, up to
    60 s, before retrying.
  - No database transaction stays open during the HTTP call.
- **Guarantee.** Delivery is at least once, made effectively once by the receiver dropping repeats
  of an `Idempotency-Key`. A repeat happens whenever the sender can't be sure a post landed:
  - the app stops after a successful post;
  - the receiver answers after the 2 s timeout;
  - marking the alert delivered fails.

  Running several app instances is a next step: claim rows with
  `FOR UPDATE SKIP LOCKED`, while receiver dedupe already makes duplicates harmless.

### Reverse a swipe (one transaction)
`POST /authorizations/{networkAuthId}/reverse`, keyed by the network's ID because that is what a
network reversal carries.
1. Look up the row. Unknown → 404. DECLINED → 409.
2. `UPDATE authorizations SET status = 'REVERSED' WHERE network_auth_id = :id AND status = 'APPROVED'`,
   returning the team and the amount. If a row changed, add the amount back to the team's
   `available_minor`.
3. Return the row, now REVERSED. If it was already REVERSED, it comes back unchanged, so a retry is safe.

The lookup comes first on purpose. Each statement sees what was committed before it started, so once
the lookup sees the row, the UPDATE is sure to see it too. Updating first could miss a swipe that
commits between the two statements, and answer 200 without releasing anything.

### Deadline and failures
- **Deadline.** Waiting for a database connection is capped at 0.25 s
  (`spring.datasource.hikari.connection-timeout`, Hikari's minimum). Each row-lock wait is capped at
  0.3 s (Postgres `lock_timeout`, set on every connection). The transaction is capped at 1 s
  (`spring.transaction.default-timeout`). The lock cap is needed because Spring applies the
  transaction timeout to each statement in whole seconds, rounded up. Without it, a swipe that waited
  0.6 s for its card would get a fresh second for the team row. Including the lookup below, a swipe
  stuck behind held rows is answered within about 1.5 s, under the ~2 s a card processor typically
  waits (Stripe Issuing uses 2 s). Test 8 proves it, measuring 0.3–0.6 s. A database that stops
  responding altogether can still delay the answer, because that lookup and the commit have no
  timeout of their own. The network's own timeout and hold expiry cover that case.
- **On any error.** The transaction rolls back. The error is caught outside the transaction, because
  Postgres aborts a transaction after an error. The answer then comes from the stored row for that
  `networkAuthId`, handled like step 1. If no row exists, the answer is DECLINED `SYSTEM_ERROR` (not
  stored). The decline is explicit because a network that gets no answer may approve the swipe
  itself. This one rule covers duplicate retries, timeouts, and a commit whose outcome is unknown:
  if that commit actually landed, the row is found and its decision is returned.
- **What's left.** If that lookup also fails, a committed hold can be left behind while we answer
  DECLINED. Hold expiry (a next step) is the backstop. If our answer is lost on the way back, the
  network decides on its own. The design assumes it then declines and sends a reversal for that
  `networkAuthId`. The write-up states both.
- **Deadlocks.** A retry racing its own reversal takes the authorization and team rows in opposite
  orders and can deadlock. Postgres aborts one side. An aborted retry answers from the stored row,
  and an aborted reversal returns an error that the network re-sends. Rare, and safe either way.

### API
- `POST /authorizations` with `{networkAuthId, cardId, amountMinor, merchantName, mcc}` →
  `200 {networkAuthId, decision, reason}`, where `decision` is APPROVED or DECLINED. A replay returns
  the original decision, even if the hold was later reversed. The only other answers are 400 for bad
  input and 409 for a reused `networkAuthId` with different details.
- `POST /authorizations/{networkAuthId}/reverse` → `200` with the updated authorization.
- `GET /authorizations/{networkAuthId}` → the stored row, including its current status.
- `GET /teams/{id}` → `{id, name, budgetMinor, availableMinor, heldMinor}`. `heldMinor` is the sum of APPROVED
  amounts. All three come from one SQL statement, so they share one snapshot and
  `budget − available = held` can be checked at any moment.
- `POST /cards/{id}/unfreeze` → `200` with the card.
- `GET /alerts` → each alert with its type, attempts, last error and whether it was delivered.

SQL goes through Spring's `JdbcClient` (a thin fluent layer over JdbcTemplate), so the queries that
make this safe are visible in the code and on camera.

## 6. Tests (real Postgres via Testcontainers, all in the default run)
All tests except test 8 use a `local` profile: a pool of 50 connections, 5 s timeouts, and a fast
alert sender (100 ms poll, backoff capped at 1 s), so the results don't depend on machine speed.
Test 8 uses the production settings above. Tests that need many swipes on one budget spread them over
many cards, one swipe each, so velocity limits don't interfere.

1. 50 ₹1,000 swipes released together from a start gate, on a ₹10,000 budget → exactly 10 approved,
   40 `BUDGET_EXCEEDED`, ₹0 available.
2. 10 parallel copies of the same request → one row, budget reduced once, identical responses.
3. Same `networkAuthId` with a different amount → 409. `amountMinor` of 0 or below → 400.
4. Frozen card, blocked category, over-limit amount, unknown card → the right reason, budget unchanged.
5. A reversal restores the budget. A second reversal changes nothing. Reversing a decline → 409.
   Replaying the reversed authorization still returns APPROVED.
6. **Naive race, forced.** A read-then-write version where every swipe reads the balance, waits at a
   barrier until all have read, then writes the balance it computed (`SET available_minor = :computed`).
   It approves all 50 on the ₹10,000 budget, and `budget − available` no longer matches the approved
   total. The write is absolute on purpose: a relative decrement would hit the CHECK constraint and
   error instead of overspending. This is test code only. The app has no unsafe path.
7. **Mixed load.** A random mix of new swipes, duplicate retries and reversals runs in parallel while
   a reader polls `GET /teams`. Every poll, and the final state, satisfy `budget − available = held`
   and `available ≥ 0`. Individual requests may fail (a deadlock, for example), so the check is on the
   totals, not on each request.
8. **Deadline.** With the production settings, hold the team row from a second connection, then swipe.
   Expect DECLINED `SYSTEM_ERROR` in under 1.5 s, no row stored, and the budget unchanged. A second
   case also holds the card row for 0.6 s. With the lock cap the swipe gives up on the card after
   0.3 s. Without it, the swipe would wait for the card, get a fresh second for the team row, and
   answer at ~1.6 s. It must also be answered in under 1.5 s.
9. **Card-testing burst.** 30 simultaneous ₹10 swipes on one card → exactly 5 pass the velocity check,
   4 `VELOCITY_LIMIT`, 1 `VELOCITY_FREEZE`, 20 `CARD_FROZEN`. The card ends FROZEN with exactly one
   card-frozen alert. After an unfreeze, the next swipe is approved.
10. **Alerts exactly once.** After test 1's burst, there is exactly one 80% alert and one 100% alert.
    A reversal followed by another swipe that crosses 80% again raises nothing new.
11. **Delivery through an outage.** While the receiver (a JDK `HttpServer` in the test) answers 503,
    alerts stay pending and their attempts rise. When it recovers, each alert is delivered and marked
    delivered. The receiver sees each `Idempotency-Key` at least once and processes it once. The demo
    covers the other kind of outage, a receiver that is stopped.

## 7. Running it and deliverables
- `docker compose up --build` starts Postgres, the app (with the `local` profile) on port 8080, and
  a small alert receiver that prints each alert once (a Python standard-library script). Seeded demo
  data: a ₹10,000 team with 50 active cards, a frozen card, one blocked category, and a card for the
  card-testing demo.
- `./mvnw test` runs the tests (needs a Docker runtime).
- `scripts/demo.sh` runs the three demos:
  - the budget burst, printing approved and declined counts, the final available budget, and the
    `budget − available = held` check;
  - the card-testing burst, printing counts by reason and the card's status;
  - the alert outage: stop the receiver, cause an alert, show it retrying in `GET /alerts`, then
    start the receiver and see the alert arrive once.

  It also runs ~2,000 swipes against a team with a large budget, spread one per card over 2,000
  seeded cards, and reports swipes per second through one team row. The write-up uses that number and
  names the machine it ran on, since disk speed sets the cap.
- Video: test 6 is the "before" shot, then the three demos against the real API.
- `README.md` (how to run, the API, the design in brief), `WRITEUP.md` (one page max), and short notes
  on how AI tools were used, kept while building.

## 8. Left to the builder
Package layout, migration tool (leaning Flyway), versions, exact seed values, error body format, the
alert payload fields, how the receiver script is written, and how the demo script and the mixed-load
test generate their traffic.
