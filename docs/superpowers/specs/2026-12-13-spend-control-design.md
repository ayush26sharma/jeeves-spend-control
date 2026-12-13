# Card Spend-Control Engine — Design

Date: 2026-12-13 · Author: Ayush Sharma · Status: revised after the round-2 spec review, for approval

## 1. What and why

This is the submission for Jeeves' Stage 2 Vibe Coding Challenge (Senior Backend Engineer). It is due
**Tue 15 Dec 2026, ~04:57 IST**. Along with the code it needs a README, a ~5-minute camera + screen video
and a one-page write-up.

**The problem.** When an employee swipes a company card, the card network asks the issuer to approve
or decline, and the answer has to follow the company's spend rules. Checking the rules for one swipe
is easy. The hard part is that many cards share one team budget. If two swipes arrive at the same
moment against the last ₹1,000, only one may be approved. Getting this wrong means the company spends
money nobody authorised.

**Why this problem.** Corporate cards and spend controls are Jeeves' core product. Real-time
approve/decline decisions are also what Ayush worked on in Jupiter Money's Risk Tech team.

**Done looks like.** One command starts the service. A demo fires 50 simultaneous ₹1,000 swipes at
a ₹10,000 team budget. Exactly 10 are approved, the budget ends at exactly ₹0, and
`budget − available = total approved`. A naive version, run under the same load, is shown approving
far more.

## 2. Scope

**In**
- Approve or decline a swipe, with a reason, within a deadline.
- Spend rules: the card is not frozen, the merchant category is not blocked for the team, the amount
  is within the card's per-transaction limit, and there is enough left in the team budget.
- An approved swipe puts a hold on the team budget. A reversal from the network releases the hold.
- Safe retries: the network may send the same request more than once, and it takes effect once.
- Proof under concurrency, through automated tests and a demo script.

**Out** (listed as next steps in the write-up)
- Capture/settlement for a different final amount (tips, hotels), partial reversals, hold expiry.
- Approvals the network makes on our behalf when we don't answer in time ("stand-in"). Recording
  them would need budgets that can go below zero, which this design forbids.
- A reversal that arrives before its own authorization.
- Per-card monthly limits. These use the same pattern: a second conditional update, card row before team row.
- Monthly budget resets, multiple currencies, real network message formats (ISO 8583), API auth,
  UI, deployment.

**Must never happen**
- Approved holds adding up to more than a team's budget, under any mix of concurrency, retries
  and reversals.
- An APPROVED answer for a swipe whose transaction failed.

## 3. Constraints
- Java 21, Spring Boot, PostgreSQL, Maven wrapper. Java is Ayush's strongest stack. The job ad lists
  Go, Python and Node/TypeScript, but the Stage 2 brief says to use whatever you work best in. The
  write-up says this in one line.
- Runs locally. Not deployed.
- This Mac has no JDK or Docker yet. **Step 0 of the build is a timed smoke test, capped at 1 hour:**
  install JDK 21 and a Docker runtime, then run one Testcontainers Postgres test. The recommended
  runtime is Docker Desktop, which Testcontainers finds with no setup. Colima also works but needs
  three environment variables and a start flag. If the hour runs out, fall back to Homebrew's
  Postgres for tests and the demo, and ship `docker-compose.yml` only as a convenience for reviewers.
- Repo: `~/jeeves-spend-control`, pushed to GitHub for the submission.
- About 1.5 days, including the README, write-up and video.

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
- `cards(id, team_id, holder_name, status ACTIVE|FROZEN, txn_limit_minor)`
- `blocked_categories(team_id, mcc)`, primary key on both columns.
- `authorizations(network_auth_id PRIMARY KEY, card_id, team_id, amount_minor CHECK (amount_minor > 0),
  merchant_name, mcc, status APPROVED|DECLINED|REVERSED, decline_reason, created_at, updated_at)`.
  The network's own ID is the key, so retries and reversals from the network find the row directly.
  `team_id` is copied from the card so a reversal always returns money to the budget it came from.

### Authorize a swipe (one transaction)
Input is validated first: missing fields or `amountMinor ≤ 0` → 400.

1. If `network_auth_id` already exists and has the same card, amount and category, return its
   original decision. If any of those differ, return 409.
2. Load the card. Unknown card → DECLINED `UNKNOWN_CARD` (answered, not stored).
3. Check the rules in order. Frozen → `CARD_FROZEN`. Blocked category → `CATEGORY_BLOCKED`.
   Amount over the card's limit → `OVER_TRANSACTION_LIMIT`.
4. If the rules pass, reserve the money:
   ```sql
   UPDATE teams SET available_minor = available_minor - :amount
   WHERE id = :teamId AND available_minor >= :amount
   ```
   1 row updated → APPROVED. 0 rows → DECLINED `BUDGET_EXCEEDED`.
5. Insert the authorization row, approved or declined, and commit.

**Why it can't overspend.** The check and the deduction are the same statement. Postgres locks the
team row, so concurrent swipes on that team take turns. After waiting, each one re-checks
`available_minor >= :amount` against the latest value. Postgres' default isolation level is enough.
Every change to `available_minor` happens in the same transaction as the authorization row that
justifies it, so `budget − available` always equals the sum of APPROVED amounts.

**Why retries are safe.** The authorization row is inserted last, keyed by `network_auth_id`. If two
copies of the same request race, the second insert fails and its whole transaction rolls back,
including any money it reserved. It then answers from the first copy's stored row (see "On any
error" below).

### Reverse a swipe (one transaction)
`POST /authorizations/{networkAuthId}/reverse`, keyed by the network's ID because that is what a
network reversal carries.
1. `UPDATE authorizations SET status = 'REVERSED' WHERE network_auth_id = :id AND status = 'APPROVED'`,
   returning the team and the amount.
2. If a row changed, add the amount back to the team's `available_minor` and commit.
3. If no row changed: already REVERSED → return it unchanged, so a retry is safe. DECLINED → 409.
   Unknown → 404.

### Deadline and failures
- **Deadline.** Waiting for a database connection is capped at 0.25 s
  (`spring.datasource.hikari.connection-timeout`, Hikari's minimum), and the transaction at 1 s
  (`spring.transaction.default-timeout`). Including the lookup below, every swipe is answered within
  about 1.5 s, under the ~2 s a card processor typically waits (Stripe Issuing uses 2 s). Test 8
  proves it.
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
- `GET /teams/{id}` → `{budgetMinor, availableMinor, heldMinor}`. `heldMinor` is the sum of APPROVED
  amounts. All three come from one SQL statement, so they share one snapshot and
  `budget − available = held` can be checked at any moment.

SQL goes through JdbcTemplate, so the queries that make this safe are visible in the code and on camera.

## 6. Tests (real Postgres via Testcontainers, all in the default run)
Tests 1–7 use a `local` profile: a pool of 50 connections and 5 s timeouts, so the results don't
depend on machine speed. Test 8 uses the production settings above.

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
   Expect DECLINED `SYSTEM_ERROR` in under 1.5 s, no row stored, and the budget unchanged.

## 7. Running it and deliverables
- `docker compose up --build` starts Postgres and the app (with the `local` profile) on port 8080,
  with seeded demo data: a ₹10,000 team, several active cards, a frozen card and one blocked category.
- `./mvnw test` runs the tests (needs a Docker runtime).
- `scripts/demo.sh` resets the demo data and fires 50 concurrent swipes. It prints the approved and
  declined counts, the final available budget, the `budget − available = held` check, and swipes per
  second. Run with a large budget and ~2,000 swipes (still 50 at a time), it gives the per-team
  throughput number for the write-up. The write-up names the machine it ran on, since disk speed
  sets that cap.
- Video: test 6 is the "before" shot, then `demo.sh` against the real API is the "after".
- `README.md` (how to run, the API, the design in brief), `WRITEUP.md` (one page max), and short notes
  on how AI tools were used, kept while building.

## 8. Left to the builder
Package layout, migration tool (leaning Flyway), versions, exact seed values, error body format, and
how the demo script and the mixed-load test generate their traffic.
