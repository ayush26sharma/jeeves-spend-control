# Card Spend-Control Engine — Design

Date: 2026-12-13 · Author: Ayush Sharma · Status: revised draft, for review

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
a ₹10,000 team budget. Exactly 10 are approved, and the budget ends at exactly ₹0.

## 2. Scope

**In**
- Approve or decline a swipe, with a reason.
- Spend rules: the card is not frozen, the merchant category is not blocked for the team, the amount
  is within the card's per-transaction limit, and there is enough left in the team budget.
- An approved swipe puts a hold on the team budget. A reversal releases the hold.
- Safe retries: the network may send the same request more than once, and it takes effect once.
- Proof under concurrency, through automated tests and a demo script.

**Out** (listed as next steps in the write-up)
- Capture/settlement for a different final amount (tips, hotels), partial reversals, hold expiry.
- Per-card monthly limits. These use the same pattern: a second conditional update, card row before team row.
- Monthly budget resets, multiple currencies, real network message formats (ISO 8583), API auth,
  UI, deployment.

**Must never happen**
- Approved holds adding up to more than a team's budget, under any mix of concurrency and retries.
- An approval when something fails. If something errors, the swipe is not approved.

## 3. Constraints
- Java 21, Spring Boot, PostgreSQL, Maven wrapper (Ayush's choice of stack).
- Runs locally with Docker Compose. Not deployed.
- This Mac has no JDK or Docker yet. Install `openjdk@21`, `colima`, `docker` and `docker-compose`
  with Homebrew.
- Repo: `~/jeeves-spend-control`, pushed to GitHub for the submission.
- About 1.5 days, including the README, write-up and video.

## 4. Approach (decided: A)

| | How budget safety works | Trade-off |
|---|---|---|
| **A ✅** | Postgres only. Check and deduct in one conditional `UPDATE` inside the swipe's transaction. | Simple and correct by construction. Swipes on the same team wait their turn on its row for a few milliseconds. That's fine for any realistic team, and it's the main trade-off to discuss. |
| B | Redis does an atomic check-and-decrement, and Postgres is written afterwards. | Faster on very busy budgets, but two sources of truth that have to be reconciled. |
| C | One worker per budget (a Kafka partition or an actor). | No lock waits, but a lot more infrastructure. |

A is what gets built. B and C go in the write-up as the path to scale.

Within A, a conditional `UPDATE` beats `SELECT … FOR UPDATE` followed by a check in Java. It is one
statement instead of lock, read, check and write, so the row stays locked for less time and there's
less code to get wrong.

## 5. Design

### Data (amounts are whole paise)
- `teams(id, name, budget_minor, available_minor)`, with
  `CHECK (available_minor BETWEEN 0 AND budget_minor)` as a safety net in the schema itself.
- `cards(id, team_id, holder_name, status ACTIVE|FROZEN, txn_limit_minor)`
- `blocked_categories(team_id, mcc)`, primary key on both columns.
- `authorizations(id, network_auth_id UNIQUE, card_id, team_id, amount_minor, merchant_name, mcc,
  status APPROVED|DECLINED|REVERSED, decline_reason, created_at, updated_at)`. `team_id` is copied
  from the card so a reversal always returns money to the budget it came from.

### Authorize a swipe (one transaction)
1. If `network_auth_id` already exists and has the same card, amount and category, return the stored
   decision. If any of those differ, return 409.
2. Load the card. Unknown card → 404.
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

**Why retries are safe.** The authorization row is inserted last, under a unique `network_auth_id`.
If two copies of the same request race, the second insert fails. Its whole transaction rolls back,
including any money it reserved, and it returns the first copy's stored decision. The duplicate-key
error has to be caught outside the transaction, because Postgres aborts the transaction on that error.

### Reverse a swipe (one transaction)
1. `UPDATE authorizations SET status = 'REVERSED' WHERE id = :id AND status = 'APPROVED'`, returning
   the team and the amount.
2. If a row changed, add the amount back to the team's `available_minor` and commit.
3. If no row changed: already REVERSED → return it unchanged, so a retry is safe. DECLINED → 409.
   Unknown → 404.

### When something fails
Any error rolls the transaction back, so nothing is reserved, and the caller gets an error response.
A card network treats no answer as a decline, so the system fails closed. Each transaction is a few
short statements, so waits on the team row last milliseconds.

### API
- `POST /authorizations` with `{networkAuthId, cardId, amountMinor, merchantName, mcc}` →
  `200 {authorizationId, decision, reason}`. A decline is a normal 200 response, not an error.
- `POST /authorizations/{id}/reverse` → `200` with the updated authorization.
- `GET /authorizations/{id}` and `GET /teams/{id}` (budget and amount available).
- Bad input → 400. Unknown card or authorization → 404. The conflicts above → 409.

SQL goes through JdbcTemplate, so the queries that make this safe are visible in the code and on camera.

## 6. Tests (real Postgres via Testcontainers)
1. 50 parallel ₹1,000 swipes on a ₹10,000 budget → exactly 10 approved, 40 `BUDGET_EXCEEDED`,
   ₹0 available.
2. 10 parallel copies of the same request → one row, budget reduced once, identical responses.
3. Same `networkAuthId` with a different amount → 409.
4. Frozen card, blocked category, over-limit amount → the right reason, budget unchanged.
5. A reversal restores the budget. A second reversal changes nothing. Reversing a decline → 409.
6. Race demo, kept out of the default test run: a deliberately naive read-then-write version approves
   more than 10 swipes under the same load. This exists only in test code. The app has no unsafe path.

## 7. Running it and deliverables
- `docker compose up --build` starts Postgres and the app on port 8080 with seeded demo data: a ₹10,000
  team, several active cards, a frozen card and one blocked category.
- `./mvnw test` runs the tests (needs Docker).
- `scripts/demo.sh` resets the demo data, fires 50 concurrent swipes, and prints the approved and
  declined counts and the final available budget.
- `README.md` (how to run, the API, the design in brief), `WRITEUP.md` (one page max), and short notes
  on how AI tools were used, kept while building.

## 8. Left to the builder
Package layout, migration tool (leaning Flyway), ID type, versions, exact seed values, error body
format, and how the demo script works.
