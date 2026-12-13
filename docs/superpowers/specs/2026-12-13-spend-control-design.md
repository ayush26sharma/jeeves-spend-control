# Corporate Card Spend-Control Engine — Design

Date: 2026-12-13 · Author: Ayush Sharma · Status: draft for approval

## 1. Intent and why

This is a submission for the Jeeves Stage 2 "Vibe Coding Challenge" (Senior Backend Engineer).
Deadline: **Tue 15 Dec 2026, ~04:57 IST** (3 days from receipt). Deliverables: code + README,
~5 min camera+screen video (problem, why, approach, code walkthrough, live demo), 1-page write-up
(problem, approach, decisions/trade-offs, AI tool usage, next steps).

**Problem.** Jeeves issues corporate cards. When an employee swipes, the card network asks the
issuer "approve or decline?" and expects an answer within a tight latency budget. The answer must
respect spend policy: merchant category rules, per-transaction limits, the employee's monthly limit
and the team's monthly budget. The hard part is **concurrency**: two swipes arriving at the same
instant against the last bit of a budget must never both be approved. Overspend is money the
company did not authorise.

**Why this problem.** It is Jeeves' core product (corporate cards / spend management), and it
continues Ayush's real-time risk decisioning work in Jupiter Money Risk Tech. A focused,
correctness-critical backend problem fits the "feature you'd ship in your first weeks" framing.

**What success looks like.** A reviewer runs one command, sees the service start, runs a demo
script that fires many concurrent swipes at a nearly empty budget, and sees that the budget lands
exactly at zero, never below. They also see that a naive implementation overspends under the same load.

## 2. Goals, non-goals, anti-goals

**Goals**
- `POST /authorizations`: approve or decline a swipe in one Postgres transaction, with a reason code.
- Policy checks: card active → merchant category (MCC) not blocked → per-transaction limit →
  employee monthly remaining → team monthly remaining.
- Approved swipes create a **hold** that reserves money from both the employee's and the team's budget.
- Lifecycle: **capture** (final amount ≤ hold, difference released), **reverse/release** (full release).
- **Idempotency**: networks retry. The same network authorization id returns the original decision
  and never double-reserves.
- **Never overspend** under concurrency, demonstrated by an automated test and a demo script.
- A deliberately **naive mode** (read-then-write) to show the race on video, off by default.
- Basic read endpoints for budgets and authorizations so the demo is visible.

**Non-goals (mention in write-up as "next")**
- Real card-network protocols (ISO 8583), PCI scope, auth/security on the API.
- Multi-currency / FX. Single currency, amounts as integer **minor units** (paise).
- Hold expiry job, refunds after capture, partial reversals, incremental auths.
- UI. Demo uses curl/scripts and SQL/JSON output.
- Deployment. Runs locally via Docker Compose.

**Anti-goals (failure even if it "works")**
- Any path where the sum of active holds + captures exceeds a budget.
- Scope creep that threatens the deadline or the video. The demo must be recorded by the night of 14 Dec.
- Code Ayush can't explain line by line in the follow-up call.

## 3. Constraints
- Stack (Ayush's decision): **Java 21 + Spring Boot 3**, **PostgreSQL 16**.
- Machine currently has no JDK, Maven or Docker. Plan installs JDK 21 (Homebrew), uses the
  **Maven wrapper** (`./mvnw`) and **Colima + Docker CLI + compose** for Postgres and Testcontainers.
- Must run locally with clear README instructions. Repo: `~/jeeves-spend-control`, pushed to GitHub.
- ~1.5 days of build time. Keep it small and readable.

## 4. Approaches considered (decided: A)

| | Approach | Trade-off |
|---|---|---|
| **A ✅** | **Postgres-only.** One DB transaction per swipe. Conditional `UPDATE ... SET remaining = remaining - :amt WHERE id = :id AND remaining >= :amt` on the employee and team budget rows, and the hold is inserted in the same transaction. | Correct by construction, few moving parts. Swipes on the same hot team budget serialize on that row. Fine at this scale, and a good trade-off to discuss. |
| B | Redis atomic Lua check-and-decrement on the hot path, async persistence to Postgres. | Sub-ms decisions, but two sources of truth that need reconciliation. Too risky for 1.5 days. Write-up: "how I'd scale". |
| C | Single writer per budget (Kafka partition by budget id / actor per budget). | No lock contention, but heavy infra and a harder demo. Write-up: alternative at scale. |

**Ayush picked A.** B and C go into the write-up as the scaling path, with when each would be worth it
(e.g. hot budgets, p99 targets, or sharding budgets into sub-allocations).

## 5. Design (decided parts)

### Data model (Flyway migrations)
- `teams(id, name)`
- `employees(id, team_id, name)`
- `cards(id, employee_id, status ACTIVE|FROZEN, per_txn_limit_minor)`
- `budgets(id, owner_type EMPLOYEE|TEAM, owner_id, period 'YYYY-MM', limit_minor, remaining_minor,
  CHECK (remaining_minor >= 0))`. The CHECK constraint is a second safety net.
- `mcc_blocks(team_id, mcc)`: blocked merchant categories per team.
- `authorizations(id, network_auth_id UNIQUE, card_id, amount_minor, mcc, merchant,
  status APPROVED_HOLD|CAPTURED|RELEASED|DECLINED, decline_reason, captured_minor,
  employee_budget_id, team_budget_id, created_at, updated_at)`.

### Authorization flow (one transaction)
1. If `network_auth_id` already exists → return the stored decision (idempotent replay). The race
   between two identical retries is settled by the UNIQUE constraint (insert-first or catch-and-reread).
2. Load card. Run the stateless checks (frozen, MCC blocked, per-txn limit) → decline with a reason.
3. Conditional UPDATE on the employee budget. If 0 rows updated → decline `EMPLOYEE_LIMIT`.
4. Conditional UPDATE on the team budget. If 0 rows updated → roll back (restores the employee budget) → decline `TEAM_BUDGET`.
5. Insert the authorization with `APPROVED_HOLD`. Commit.

- **Lock ordering**: always employee budget, then team budget, to avoid deadlocks.
- Declines are also persisted (for audit and idempotency) in a separate short transaction after rollback.
- Isolation: READ COMMITTED is enough, because the conditional UPDATE re-checks the row under its row lock.

### Edge-case decisions (builder's calls, approved with this doc)
- **Same `network_auth_id`, different payload** (amount/card/MCC differ): reject with **422
  `IDEMPOTENCY_CONFLICT`**. Store a payload fingerprint (hash of card, amount, mcc, merchant) on the
  authorization row and compare it on replay.
- **Contention / timeouts → fail closed.** Set Postgres `lock_timeout` (≈1s) and statement timeout on
  the authorization transaction, with a Hikari pool of ~20. A lock or pool timeout returns **DECLINED
  `SYSTEM_TIMEOUT`** (HTTP 200, a decision), never a 5xx, because for a card network "no answer" = decline.
  The concurrency test asserts `approved == N` and `approved + declined == total`, and `remaining`
  never below 0.
- **Missing budget row** for the period → DECLINED `NO_BUDGET`.
- **Budget period** = current month in Asia/Kolkata.
- **Repeat capture**: same amount returns the stored result, a different amount → 409.

### Capture / release
- `POST /authorizations/{id}/capture {amount_minor}`: requires `APPROVED_HOLD`, amount ≤ hold.
  Releases `hold - captured` back to both budgets and sets `CAPTURED`. Idempotent on state.
- `POST /authorizations/{id}/release`: `APPROVED_HOLD` → `RELEASED`, returns the full amount to both budgets.
- State changes use a conditional UPDATE on `status`, so a double capture/release is a no-op or a 409.

### Naive mode (demo only)
A separate endpoint, **`POST /demo/naive/authorizations`**, exists only when the `demo` Spring profile
is active (on in the local compose setup, off otherwise). The real `POST /authorizations` can never
reach the unsafe path, and the demo runs naive then safe back-to-back with no restart. The naive path
does steps 3–4 as "SELECT remaining → check in Java → UPDATE remaining = :newValue". A small
configurable sleep between read and write makes the race reliable for the test and the video. Under concurrency this overspends, unless the CHECK
constraint trips. For the demo, the naive path writes an absolute value, so it shows lost updates
(budget never goes negative but approvals exceed the limit). This shows what goes wrong without the fix.

### API
- `POST /authorizations` → `{decision: APPROVED|DECLINED, reason, authorizationId}`
- `POST /authorizations/{id}/capture`, `POST /authorizations/{id}/release`
- `GET /budgets?ownerType=&ownerId=` and `GET /authorizations?cardId=`
- `POST /demo/reset`: reseeds the demo data.
- Errors via Spring `ProblemDetail`.

### Tests
- Unit tests for the policy-check ordering.
- Integration tests with **Testcontainers Postgres**:
  - 50 parallel swipes against a budget that fits N → exactly N approved, remaining = 0 (or the exact residual).
  - Same `network_auth_id` sent concurrently → one hold.
  - Capture partial → difference released. Release → full restore. Double capture → no double release.
  - Team budget exhausted while the employee limit is fine → `TEAM_BUDGET` and the employee budget is unchanged.
  - Naive mode test showing approvals > limit (documents the bug the design prevents).

### Demo + deliverables
- `docker compose up` (Postgres + app) and `./mvnw spring-boot:run` as an alternative.
- `scripts/demo.sh`: reset → fire 50 concurrent swipes (e.g. `xargs -P`) at a ₹10,000 team budget
  with ₹1,000 swipes → print approved count and remaining. Run naive vs safe.
- Simple latency print (p50/p99 from the load script).
- `README.md` (run, API, design summary), `WRITEUP.md` (1 page), and a video script outline.
- AI usage is logged as we go (what Claude did, what Ayush reviewed or changed) for the write-up.

## 6. Left to the builder
- Package layout, JdbcTemplate vs Spring Data (lean: **JdbcTemplate** so the SQL is visible on camera).
- Exact seed data values, demo script mechanics, logging format.
- Whether the app also runs in Docker or only Postgres does (lean: both via compose).
