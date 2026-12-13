# Card Spend-Control Engine Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the service the spec describes. It approves or declines card swipes against shared team budgets without ever overspending, stops card testing, and delivers budget alerts exactly once. Tests and a one-command demo prove each of these.

**Architecture:** One Spring Boot app on Postgres. A swipe is one transaction, in this order:
1. Lock the card row.
2. Apply the rules.
3. Reserve the money with a conditional `UPDATE … RETURNING`.
4. Write any alert to an outbox table.
5. Insert the authorization row last.

If anything fails, the answer comes from the stored row, or is `DECLINED SYSTEM_ERROR` when there is none. A scheduled sender posts outbox rows to a webhook and retries until they're delivered. Code is grouped by feature (`authorization`, `budget`, `card`, `alert`). All SQL is plain SQL through `JdbcClient`.

**Tech Stack:** Java 21, Spring Boot 4.2.0 (Spring Framework 7.1, Jackson 3.1, HikariCP 7.1), PostgreSQL 17, Flyway 12, JUnit 6 + AssertJ + Awaitility, Testcontainers 2.0, Docker Compose, Maven wrapper.

**Spec:** `docs/superpowers/specs/2026-12-13-spend-control-design.md`. Read it first. This plan cites its sections (§) and test numbers rather than repeating its reasoning.

## Global Constraints

- **Project.** Generate it from start.spring.io:
  - Boot 4.2.x, Java 21, Maven.
  - Group `dev.spendcontrol`, artifact `spend-control`, package `dev.spendcontrol`.
  - Dependencies `web,jdbc,postgresql,flyway,validation,testcontainers`, and nothing else (no JPA, Lombok, Redis, Kafka or Actuator). Awaitility already comes with the test starters.
- **Shell.** Commands assume JDK 21 and Docker on the PATH, with Docker Desktop running:
  `export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; export PATH="$JAVA_HOME/bin:$HOME/.docker/bin:$PATH"`
- **SQL.**
  - All SQL is plain SQL through Spring's `JdbcClient` (the fluent API over `JdbcTemplate`), kept in the repository classes.
  - Rows are mapped with explicit lambda `RowMapper`s.
- **Money.** Whole paise only: `bigint` columns ending in `_minor`, `long` in Java. Never `double` or `BigDecimal`.
- **Time.** Timestamps are `timestamptz` set by Postgres `now()` and read as `OffsetDateTime`. pgjdbc 42.7 can't read `Instant`.
- **Transactions.**
  - Use the auto-configured `TransactionTemplate` at Postgres' default isolation (READ COMMITTED).
  - Don't put `@Transactional` on the swipe path, so the transaction boundary is visible in the code.
- **Lock order.** A swipe locks its card row (`SELECT … FOR UPDATE`) before its team row. Nothing locks a team row and then a card row.
- **Production settings.** These go in `application.yml`. Spec §5 "Deadline" explains them, and test 8 proves them.
  - `spring.datasource.hikari.connection-timeout: 250` (ms; Hikari's minimum)
  - `spring.datasource.hikari.connection-init-sql: "SET lock_timeout = '300ms'"`
  - `spring.transaction.default-timeout: 1s`
- **`local` profile.** This goes in `application-local.yml`. All tests except test 8 use it, and so does Docker Compose.
  - `maximum-pool-size: 50`
  - `connection-timeout: 5000`
  - `connection-init-sql: "SET lock_timeout = '5s'"`
  - `default-timeout: 5s`
  - The alert sender's `poll-interval: 100ms` and `backoff-cap: 1s`
- **Velocity.**
  - `spend.velocity.max-attempts: 5`
  - `spend.velocity.freeze-at: 10`
  - `spend.velocity.window: 60s`
- **Alerts.**
  - Thresholds are 80 and 100.
  - Event keys are `BUDGET_80:<teamId>`, `BUDGET_100:<teamId>` and `CARD_FROZEN:<networkAuthId>`.
  - The sender polls every `1s` and uses a 2 s HTTP timeout.
  - Retries back off 1 s, 2 s, 4 s, … capped at `60s`.
  - Each post carries the header `Idempotency-Key: <event_key>`.
  - No database transaction is open during the HTTP call.
- **Decline reasons**, exactly: `UNKNOWN_CARD, CARD_FROZEN, VELOCITY_LIMIT, VELOCITY_FREEZE, CATEGORY_BLOCKED, OVER_TRANSACTION_LIMIT, BUDGET_EXCEEDED, SYSTEM_ERROR`.
- **API.** Exactly spec §5 "API".
  - A swipe always gets `200` with APPROVED or DECLINED. The only exceptions are `400` for bad input and `409` for a reused `networkAuthId`. A swipe never gets a `500`.
  - Other errors (`404` for an unknown id, `409` for a conflict) return problem-details bodies (`spring.mvc.problemdetails.enabled: true`).
- **Tests.**
  - They run against real Postgres (`postgres:17-alpine`) through Testcontainers, all in `./mvnw test`.
  - Tests that put many swipes on one budget use one swipe per card.
- **Scope.** Nothing beyond spec §2 "In": no auth, UI, deployment, extra endpoints or extra tables.
- **Git.**
  - Work on branch `build` and merge it to `main` at the end.
  - Commit after each task. Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
  - Each task's commit also appends one line to `docs/ai-notes.md`: what the AI produced, what was checked by hand, and what got corrected.
  - Nothing is pushed to GitHub until Ayush says so.
- **Clock checkpoints (IST).** If time runs short, Task 7 is cut first.
  - Task 2 is committed by about 01:30 Mon 14 Dec.
  - Core (Tasks 1–4) is green by Mon 12:00. If it isn't, Task 7 is cut:
    - Alerts are still recorded exactly once and listed by `GET /alerts`, and Demo 3 shows that.
    - Test 11, the sender and the Compose receiver are dropped.
    - The write-up lists delivery as a next step.
  - Decide on an extension by Mon 18:00. One can only be requested before the deadline.
  - After Tasks 3, 5 and 7, Ayush spends 10 minutes explaining that task's code path back, without the plan open. The notes seed the video script. This doesn't pause the build.

## Review Focus

1. **Fractional amounts.** `{"amountMinor": 10.5}` must get `400` and must never be truncated to 10. Jackson 3.1 accepts floats for integer fields by default (`ACCEPT_FLOAT_AS_INT` is on; checked in the jar). Pinned in Task 2.
2. **Card-limit boundary.** An amount exactly at the card's limit is approved, and one paisa over is `OVER_TRANSACTION_LIMIT`. Task 2.
3. **Velocity is per card.** Right after a burst freezes one card, a swipe on another card of the same team is still approved. Task 5.
4. **Both thresholds at once.** One swipe that crosses 80% and 100% together raises both alerts, once each. Task 6.
5. **Unknown ids.** Reverse, `GET /authorizations/{id}`, `GET /teams/{id}` and unfreeze each return `404` with a problem body for an unknown id, never `500`. Tasks 4 and 5.

## Files

```
pom.xml, mvnw, .mvn/                     generated (Task 1)
Dockerfile, .dockerignore, compose.yaml  Task 8
scripts/demo.sh                          fresh stack + the three demos + throughput run (Task 8)
scripts/Burst.java                       concurrent swipe client: `java scripts/Burst.java …` (Task 8)
scripts/alert_receiver.py                stdlib webhook receiver, prints each alert once (Task 8)
README.md (Task 8), WRITEUP.md (Task 9), docs/ai-notes.md (one line per task)
src/main/resources/
  application.yml, application-local.yml
  db/migration/V1__core.sql              teams, cards, blocked_categories, authorizations (Task 1)
  db/migration/V2__velocity.sql          cards.velocity_since + (card_id, created_at) index (Task 5)
  db/migration/V3__alerts.sql            the alerts outbox (Task 6)
  db/seed/V100__demo_seed.sql            demo data; only Compose adds this location (Task 8)
src/main/java/dev/spendcontrol/
  SpendControlApplication.java
  authorization/  SwipeRequest, SwipeResponse, Decision, DeclineReason, AuthorizationStatus,
                  StoredAuthorization, AuthorizationRepository, AuthorizationService, AuthorizationController
  budget/         TeamRepository, TeamController
  card/           Card, CardStatus, CardRepository, CardController, VelocityProperties
  alert/          BudgetThresholds, AlertOutbox, AlertSender, AlertProperties, AlertController
src/test/java/dev/spendcontrol/
  helpers:  TestcontainersConfiguration (generated), IntegrationTest, TestData, Concurrently, TestAlertReceiver
  tests:    SchemaTest, BudgetRaceTest, PolicyDeclineTest, SwipeApiTest, DuplicateSwipeTest, DeadlineTest,
            ReversalTest, MixedLoadTest, CardTestingTest, BudgetThresholdsTest, BudgetAlertsTest,
            AlertBackoffTest, AlertDeliveryTest
```

---

### Task 1: Project skeleton, core schema, test harness

**Files:**
- Create (generated): `pom.xml`, `mvnw`, `mvnw.cmd`, `.mvn/`, `.gitignore`, `.gitattributes`, `src/main/java/dev/spendcontrol/SpendControlApplication.java`, `src/test/java/dev/spendcontrol/TestcontainersConfiguration.java`
- Create: `src/main/resources/application.yml`, `src/main/resources/application-local.yml`, `src/main/resources/db/migration/V1__core.sql`
- Test: `src/test/java/dev/spendcontrol/IntegrationTest.java`, `TestData.java`, `SchemaTest.java`

**Interfaces:**
- Produces:
  - `abstract class IntegrationTest`, annotated `@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("local") @Import({TestcontainersConfiguration.class, TestData.class})`. Its fields are `protected TestData data`, `protected MockMvcTester mvc` and `protected JdbcClient jdbc`. Every `local` test extends it, so they all share one Spring context and one Postgres container. In Boot 4, `@AutoConfigureMockMvc` lives in `org.springframework.boot.webmvc.test.autoconfigure`, and `MockMvcTester` in `org.springframework.test.web.servlet.assertj`.
  - `class TestData`, constructed with a `JdbcClient` and registered through `@Import`:
    - `long team(long budgetMinor)`: available starts equal to the budget
    - `long card(long teamId)`: ACTIVE, `txn_limit_minor = 500_000` (₹5,000)
    - `long card(long teamId, String status, long txnLimitMinor)`
    - `List<Long> cards(long teamId, int count)`: ACTIVE, ₹5,000 limit
    - `void blockCategory(long teamId, String mcc)`
    - `long available(long teamId)`
    - `long approvedTotal(long teamId)`: the sum of APPROVED amounts

- [ ] **Step 1: Generate the project into the repo on a new branch**

```bash
cd ~/jeeves-spend-control && git checkout -b build
curl -sf https://start.spring.io/starter.zip -d type=maven-project -d language=java -d javaVersion=21 \
  -d groupId=dev.spendcontrol -d artifactId=spend-control -d name=spend-control -d packageName=dev.spendcontrol \
  -d dependencies=web,jdbc,postgresql,flyway,validation,testcontainers -o "$TMPDIR/starter.zip"
unzip -q -o "$TMPDIR/starter.zip" -d .
rm HELP.md src/main/resources/application.properties \
   src/test/java/dev/spendcontrol/SpendControlApplicationTests.java src/test/java/dev/spendcontrol/TestSpendControlApplication.java
```

In `TestcontainersConfiguration`, change the image to `postgres:17-alpine`.

- [ ] **Step 2: Write the two config files**

```yaml
# application.yml — production settings (spec §5 "Deadline")
spring:
  application.name: spend-control
  datasource:
    url: jdbc:postgresql://localhost:5432/spend
    username: spend
    password: spend
    hikari:
      connection-timeout: 250                          # ms; Hikari's minimum
      connection-init-sql: "SET lock_timeout = '300ms'"
  transaction:
    default-timeout: 1s
```

```yaml
# application-local.yml — tests (except test 8) and Compose
spring:
  datasource:
    hikari:
      maximum-pool-size: 50
      connection-timeout: 5000
      connection-init-sql: "SET lock_timeout = '5s'"
  transaction:
    default-timeout: 5s
```

- [ ] **Step 3: Write the failing test** `SchemaTest extends IntegrationTest`, along with `IntegrationTest` and `TestData`

```java
@Test void availableCannotGoBelowZero()   // UPDATE teams SET available_minor = -1 → DataIntegrityViolationException
@Test void availableCannotExceedBudget()  // SET available_minor = budget_minor + 1 → DataIntegrityViolationException
@Test void amountMustBePositive()         // INSERT an authorization with amount_minor 0 → DataIntegrityViolationException
```

- [ ] **Step 4: Run it and see it fail**

Run: `./mvnw test -Dtest=SchemaTest`
Expected: FAIL, with `relation "teams" does not exist`.

- [ ] **Step 5: Write `V1__core.sql`**

```sql
CREATE TABLE teams (
  id              bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,   -- BY DEFAULT: the seed uses fixed ids
  name            text   NOT NULL,
  budget_minor    bigint NOT NULL,
  available_minor bigint NOT NULL,
  CHECK (available_minor BETWEEN 0 AND budget_minor)
);
CREATE TABLE cards (
  id              bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  team_id         bigint NOT NULL REFERENCES teams,
  holder_name     text   NOT NULL,
  status          text   NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN')),
  txn_limit_minor bigint NOT NULL
);
CREATE TABLE blocked_categories (
  team_id bigint NOT NULL REFERENCES teams,
  mcc     text   NOT NULL,
  PRIMARY KEY (team_id, mcc)
);
CREATE TABLE authorizations (
  network_auth_id text        PRIMARY KEY,
  card_id         bigint      NOT NULL REFERENCES cards,
  team_id         bigint      NOT NULL REFERENCES teams,
  amount_minor    bigint      NOT NULL CHECK (amount_minor > 0),
  merchant_name   text        NOT NULL,
  mcc             text        NOT NULL,
  status          text        NOT NULL CHECK (status IN ('APPROVED', 'DECLINED', 'REVERSED')),
  decline_reason  text,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now()
);
```

- [ ] **Step 6: Run it and see it pass**

Run: `./mvnw test -Dtest=SchemaTest`
Expected: `Tests run: 3, Failures: 0, Errors: 0` and `BUILD SUCCESS`.

- [ ] **Step 7: Commit** with message `Scaffold Spring Boot 4 project with core schema and Testcontainers harness`.

---

### Task 2: Authorize a swipe

Spec §5 "Authorize a swipe", steps 1–3 and 5–7. Step 4, velocity, comes in Task 5.

**Files:**
- Create:
  - `authorization/`: `SwipeRequest`, `SwipeResponse`, `Decision`, `DeclineReason`, `AuthorizationStatus`, `StoredAuthorization`, `AuthorizationRepository`, `AuthorizationService`, `AuthorizationController`
  - `card/`: `Card`, `CardStatus`, `CardRepository`
  - `budget/`: `TeamRepository`
- Modify: `application.yml`, `TestData`
- Test: `Concurrently.java`, `BudgetRaceTest.java` (tests 1 and 6), `PolicyDeclineTest.java` (test 4), `SwipeApiTest.java` (test 3)

**Interfaces:**
- Consumes: Task 1's `IntegrationTest` and `TestData`.
- Produces:

```java
// authorization
record SwipeRequest(@NotBlank String networkAuthId, @NotNull Long cardId, @NotNull @Positive Long amountMinor,
                    @NotBlank String merchantName, @NotNull @Pattern(regexp = "\\d{4}") String mcc)
enum Decision { APPROVED, DECLINED }
enum DeclineReason { UNKNOWN_CARD, CARD_FROZEN, VELOCITY_LIMIT, VELOCITY_FREEZE, CATEGORY_BLOCKED,
                     OVER_TRANSACTION_LIMIT, BUDGET_EXCEEDED, SYSTEM_ERROR }
enum AuthorizationStatus { APPROVED, DECLINED, REVERSED }
record SwipeResponse(String networkAuthId, Decision decision, DeclineReason reason)
       // static approved(String networkAuthId), declined(String networkAuthId, DeclineReason reason)
record StoredAuthorization(String networkAuthId, long cardId, long teamId, long amountMinor, String merchantName,
                           String mcc, AuthorizationStatus status, DeclineReason declineReason,
                           OffsetDateTime createdAt, OffsetDateTime updatedAt)
class AuthorizationRepository { Optional<StoredAuthorization> find(String networkAuthId);
                                void insert(SwipeRequest req, long teamId, AuthorizationStatus status, DeclineReason reason); }
class AuthorizationService    { SwipeResponse authorize(SwipeRequest req); }
// card
enum CardStatus { ACTIVE, FROZEN }
record Card(long id, long teamId, String holderName, CardStatus status, long txnLimitMinor)
class CardRepository { Optional<Card> lockForSwipe(long cardId); }
// budget
class TeamRepository { Optional<Reservation> reserve(long teamId, long amountMinor);   // values after the reserve
                       boolean blocksCategory(long teamId, String mcc);
                       record Reservation(long budgetMinor, long availableMinor) {} }
// tests
TestData:     static SwipeRequest swipe(long cardId, long amountMinor)  // fresh UUID id, "Test Merchant", mcc "5734"
              int storedRows(String networkAuthId)
Concurrently: static <T> List<T> run(int n, IntFunction<T> task)
              // n threads released together from a start gate; results in index order; rethrows a task's exception
```

- [ ] **Step 1: Write the failing tests**

`BudgetRaceTest extends IntegrationTest`. Tests 1 and 6 sit side by side, because the video shows them together.

```java
@Test void conditionalUpdateNeverOverspends() {            // spec test 1
  long team = data.team(1_000_000); List<Long> cards = data.cards(team, 50);
  var out = Concurrently.run(50, i -> service.authorize(TestData.swipe(cards.get(i), 100_000)));
  assertThat(out).filteredOn(r -> r.decision() == APPROVED).hasSize(10);
  assertThat(out).filteredOn(r -> r.reason() == BUDGET_EXCEEDED).hasSize(40);
  assertThat(data.available(team)).isZero();
  assertThat(data.approvedTotal(team)).isEqualTo(1_000_000);          // budget − available = total approved
}
@Test void naiveReadThenWriteOverspends() {                 // spec test 6: test code only, never in the app
  // 50 threads, one per card. Each reads available_minor, waits at a CyclicBarrier(50) until all have read,
  // then, if it read enough, runs UPDATE teams SET available_minor = :computed (an absolute write)
  // and inserts an APPROVED authorization row.
  assertThat(approvals).isEqualTo(50);
  assertThat(data.approvedTotal(team)).isGreaterThan(1_000_000)
      .isNotEqualTo(1_000_000 - data.available(team));
}
```

`PolicyDeclineTest extends IntegrationTest` (spec test 4, plus Review Focus 2). For each decline, check that the budget is unchanged and that the row is stored as DECLINED with that reason. The unknown card is the exception: nothing is stored for it.
- Frozen card (`data.card(team, "FROZEN", 500_000)`) → `CARD_FROZEN`
- Category blocked for the team → `CATEGORY_BLOCKED`
- `500_001` on a `500_000` limit → `OVER_TRANSACTION_LIMIT`; exactly `500_000` → APPROVED
- Card id `999_999_999` → `UNKNOWN_CARD`, and `storedRows == 0`

`SwipeApiTest extends IntegrationTest` (spec test 3 and Review Focus 1). Each case posts JSON to `/authorizations` through `mvc`:
- An approvable swipe → `200 {"networkAuthId": …, "decision": "APPROVED", "reason": null}`.
- The same body posted twice → identical responses, and the budget is reduced once.
- The same `networkAuthId` with a different `amountMinor` → `409`.
- `amountMinor` of `0` or `-5` → `400`.
- `amountMinor` of `10.5` → `400`, and nothing is stored.
- A missing `cardId`, or an `mcc` of `"12a"` → `400`.

- [ ] **Step 2: Run them and see them fail**

Run: `./mvnw test -Dtest='BudgetRaceTest,PolicyDeclineTest,SwipeApiTest'`
Expected: compilation failure, because the types don't exist yet.

- [ ] **Step 3: Write the repositories.** The SQL that makes this safe:
  - `lockForSwipe`: `SELECT id, team_id, holder_name, status, txn_limit_minor FROM cards WHERE id = :id FOR UPDATE`
  - `reserve`: spec §5 step 6, verbatim. Map `RETURNING budget_minor, available_minor` to a `Reservation`; no row means empty.
  - `blocksCategory`: `SELECT EXISTS (SELECT 1 FROM blocked_categories WHERE team_id = :teamId AND mcc = :mcc)`
  - `insert`: a plain `INSERT` with no `ON CONFLICT`. A duplicate has to fail so that its whole transaction rolls back.

- [ ] **Step 4: Write `AuthorizationService`**

```java
public SwipeResponse authorize(SwipeRequest req) {
    return tx.execute(status -> decide(req))          // spec steps 1–7, one transaction
             .orElseGet(() -> answerFromStoredRow(req));
}
// private Optional<SwipeResponse> decide(SwipeRequest req): empty when step 1 finds the id already stored
//   1  authorizations.find(id) present          → Optional.empty()
//   2  cards.lockForSwipe(cardId) empty         → declined(UNKNOWN_CARD), not stored
//   3  status FROZEN                            → CARD_FROZEN
//   5  blocksCategory → CATEGORY_BLOCKED;  amountMinor > txnLimitMinor → OVER_TRANSACTION_LIMIT
//   6  no reason yet: teams.reserve(...) present → APPROVED, else BUDGET_EXCEEDED
//   7  authorizations.insert(req, card.teamId(), APPROVED or DECLINED, reason); return the response
// private SwipeResponse answerFromStoredRow(SwipeRequest req): find(id)
//   same cardId, amountMinor and mcc → the original decision (APPROVED or REVERSED → APPROVED;
//     DECLINED → DECLINED with the stored reason)
//   different details → throw new ResponseStatusException(CONFLICT, "networkAuthId already used for a different swipe")
//   no row → declined(SYSTEM_ERROR)
```

- [ ] **Step 5: Wire up HTTP**
  - `AuthorizationController` gets `@PostMapping("/authorizations") SwipeResponse authorize(@Valid @RequestBody SwipeRequest req)`.
  - Add to `application.yml`:
    - `spring.jackson.deserialization.accept-float-as-int: false`
    - `spring.mvc.problemdetails.enabled: true`

- [ ] **Step 6: Run the tests and see them pass**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`. All tests pass, including `SchemaTest`.

- [ ] **Step 7: Commit** with message `Authorize swipes with a conditional budget reservation and idempotent replays`.

---

### Task 3: One error rule and the deadline

Spec §5 "Deadline and failures", tests 2 and 8.

**Files:**
- Modify: `AuthorizationService.java`
- Test: `DuplicateSwipeTest.java`, `DeadlineTest.java`

**Interfaces:**
- Consumes: Task 2's `AuthorizationService`.
- Produces: no new API. From here on, `authorize` throws nothing except the deliberate 409.

- [ ] **Step 1: Write the failing tests**

`DuplicateSwipeTest extends IntegrationTest` (spec test 2):

```java
long team = data.team(1_000_000); long card = data.card(team);
SwipeRequest same = TestData.swipe(card, 100_000);
var out = Concurrently.run(10, i -> service.authorize(same));
assertThat(out).containsOnly(SwipeResponse.approved(same.networkAuthId()));
assertThat(data.storedRows(same.networkAuthId())).isEqualTo(1);
assertThat(data.available(team)).isEqualTo(900_000);
```

`DeadlineTest` (spec test 8) does not extend `IntegrationTest`. It is annotated `@SpringBootTest @Import({TestcontainersConfiguration.class, TestData.class})`, has no profile, and so runs with the production settings. In both cases below, a second connection from the `DataSource` holds the team row with `setAutoCommit(false)` and `SELECT … FOR UPDATE`, and rolls back at the end. Each case asserts all of the following:
- The answer is DECLINED `SYSTEM_ERROR`.
- It arrives in under 1,500 ms, measured around `service.authorize`.
- `storedRows == 0`.
- `available` is unchanged.

The cases:
- `heldTeamRowIsAnsweredInTime`: one swipe.
- `twoLockWaitsAreAnsweredInTime`: a third connection also holds the swipe's card row and rolls back 600 ms after the swipe starts. Without the `lock_timeout` cap, this swipe takes about 1.6 s. Spring applies the transaction timeout to each statement in whole seconds, rounded up, so the team-row wait gets a fresh second.

- [ ] **Step 2: Run them and see them fail**

Run: `./mvnw test -Dtest='DuplicateSwipeTest,DeadlineTest'`
Expected: FAIL. The losing copies throw `DuplicateKeyException`. The held rows produce `UncategorizedSQLException` (SQLState `55P03`, lock not available) escaping `authorize`.

- [ ] **Step 3: Add the rule.** Every failure goes to the same answer path as a replay:

```java
public SwipeResponse authorize(SwipeRequest req) {
    try {
        Optional<SwipeResponse> fresh = tx.execute(status -> decide(req));
        if (fresh.isPresent()) return fresh.get();
    } catch (RuntimeException e) {        // already rolled back; caught outside the aborted transaction
        log.warn("swipe {} failed, answering from its stored row: {}", req.networkAuthId(), e.toString());
    }
    return answerFromStoredRow(req);      // stored decision, 409, or DECLINED SYSTEM_ERROR
}
```

In `answerFromStoredRow`, catch a lookup failure, log it at ERROR, and treat it as "no row".

- [ ] **Step 4: Run the full suite**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`.

- [ ] **Step 5: Commit** with message `Answer every failed swipe from its stored row or as SYSTEM_ERROR, within the deadline`.

---

### Task 4: Reversals, reads, and the mixed-load proof

Spec §5 "Reverse a swipe" and "API", tests 5 and 7.

**Files:**
- Modify: `AuthorizationRepository`, `AuthorizationService`, `AuthorizationController`, `TeamRepository`
- Create: `budget/TeamController.java`
- Test: `ReversalTest.java`, `MixedLoadTest.java`

**Interfaces:**
- Consumes: Task 3's `AuthorizationService`.
- Produces:

```java
AuthorizationRepository: Optional<Reversal> markReversed(String networkAuthId)
                         record Reversal(long teamId, long amountMinor) {}
TeamRepository:          void release(long teamId, long amountMinor)
                         Optional<TeamView> view(long teamId)
                         record TeamView(long id, String name, long budgetMinor, long availableMinor, long heldMinor) {}
AuthorizationService:    StoredAuthorization reverse(String networkAuthId)
                         // unknown → 404; DECLINED → 409; already REVERSED → returned unchanged
HTTP: POST /authorizations/{networkAuthId}/reverse → StoredAuthorization
      GET  /authorizations/{networkAuthId}         → StoredAuthorization (404 if unknown)
      GET  /teams/{id}                             → TeamView (404 if unknown)
```

- [ ] **Step 1: Write the failing tests**

`ReversalTest extends IntegrationTest` (spec test 5 and Review Focus 5). Calls go through `mvc`.
- `reversalRestoresBudgetAndIsIdempotent`:
  1. Approve ₹1,000 on a ₹10,000 team, so available is `900_000`.
  2. Reverse it → `200`, status `REVERSED`, available `1_000_000`.
  3. Reverse it again → `200`, still `REVERSED`, available still `1_000_000`.
  4. Replay the original swipe → `200` with decision `APPROVED`.
  5. `GET /authorizations/{id}` → status `REVERSED`.
  6. `GET /teams/{team}` → `budgetMinor 1000000, availableMinor 1000000, heldMinor 0`.
- `reversingADeclineIs409`: decline a swipe for being over the limit, then reverse it → `409`.
- `unknownIdsAre404`: `POST /authorizations/nope/reverse`, `GET /authorizations/nope` and `GET /teams/999999999` each → `404` with content type `application/problem+json`.

`MixedLoadTest extends IntegrationTest` (spec test 7):
- **Setup.** A ₹10,000 team with 100 cards. 300 operations run on 16 threads, each picked from a seeded `Random`:
  - a new swipe of ₹100–₹2,000, where the k-th new swipe goes to card `k % 100` (at most 2 per card);
  - a duplicate of an earlier swipe;
  - a reversal of an earlier swipe.
- **Poller.** While the operations run, a poller thread calls `teams.view(team)` in a loop. Every snapshot must satisfy `budget − available == held` and `available >= 0`.
- **Failures.** An exception from a single operation is counted, not fatal (a retry racing its own reversal can deadlock).
- **Assert:**
  - No snapshot was bad.
  - The final view satisfies the invariant.
  - The final `heldMinor` equals `data.approvedTotal(team)`.

- [ ] **Step 2: Run them and see them fail**

Run: `./mvnw test -Dtest='ReversalTest,MixedLoadTest'`
Expected: compilation failure.

- [ ] **Step 3: Implement**
  - `markReversed`: `UPDATE authorizations SET status = 'REVERSED', updated_at = now() WHERE network_auth_id = :id AND status = 'APPROVED' RETURNING team_id, amount_minor`
  - `release`: `UPDATE teams SET available_minor = available_minor + :amount WHERE id = :teamId`
  - `view` is one statement, so all three numbers come from one snapshot:

    ```sql
    SELECT t.id, t.name, t.budget_minor, t.available_minor,
           (SELECT coalesce(sum(a.amount_minor), 0) FROM authorizations a
             WHERE a.team_id = t.id AND a.status = 'APPROVED') AS held_minor
    FROM teams t WHERE t.id = :id
    ```

  - `reverse` runs in one `tx.execute`:
    - If `markReversed` returns a row, `release` the amount and return `find(id)`.
    - Otherwise call `find(id)`: absent → `404`, `DECLINED` → `409`, `REVERSED` → return it.
  - In the controllers, an unknown id throws `new ResponseStatusException(NOT_FOUND)`.

- [ ] **Step 4: Run the full suite**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`.

- [ ] **Step 5: Commit** with message `Add network-keyed reversals, team and authorization reads, and the mixed-load invariant test`.

---

### Task 5: Card-testing defense

Spec §5 "Card-testing defense", test 9.

**Files:**
- Create: `db/migration/V2__velocity.sql`, `card/VelocityProperties.java`, `card/CardController.java`
- Modify:
  - `CardRepository`, `AuthorizationRepository`, `AuthorizationService`
  - `SpendControlApplication`: add `@ConfigurationPropertiesScan`
  - `application.yml`, `TestData`
- Test: `CardTestingTest.java`

**Interfaces:**
- Consumes: Task 2's `decide` and `CardRepository`.
- Produces:

```java
@ConfigurationProperties("spend.velocity") record VelocityProperties(int maxAttempts, int freezeAt, Duration window)
AuthorizationRepository: int attemptsInWindow(long cardId, Duration window)  // stored attempts, not counting this one
CardRepository:          void freeze(long cardId)
                         Optional<Card> unfreeze(long cardId)                // ACTIVE, velocity_since = now()
HTTP:                    POST /cards/{id}/unfreeze → Card (404 if unknown)
TestData:                String cardStatus(long cardId)
```

- [ ] **Step 1: Write the failing test** `CardTestingTest extends IntegrationTest` (spec test 9 and Review Focus 3)
  - `burstOnOneCardFreezesItAtTheTenthAttempt`:
    1. Create a ₹10,000 team with two cards, `card` and `otherCard`.
    2. `Concurrently.run(30, …)` sends ₹10 swipes on `card`.
    3. Assert the counts: 5 `APPROVED`, 4 `VELOCITY_LIMIT`, 1 `VELOCITY_FREEZE`, 20 `CARD_FROZEN`.
    4. Assert `cardStatus(card)` is `"FROZEN"`.
    5. A ₹10 swipe on `otherCard` → `APPROVED`.
    6. `POST /cards/{card}/unfreeze` → `200` with status `"ACTIVE"`.
    7. The next ₹10 swipe on `card` → `APPROVED`.
  - `unfreezeUnknownCardIs404`: `POST /cards/999999999/unfreeze` → `404`.

- [ ] **Step 2: Run it and see it fail**

Run: `./mvnw test -Dtest=CardTestingTest`
Expected: compilation failure, then FAIL with 30 approvals.

- [ ] **Step 3: Write `V2__velocity.sql`**

```sql
ALTER TABLE cards ADD COLUMN velocity_since timestamptz;
CREATE INDEX authorizations_card_recent ON authorizations (card_id, created_at);
```

- [ ] **Step 4: Implement**
  - In `application.yml`, add `spend.velocity: { max-attempts: 5, freeze-at: 10, window: 60s }`.
  - `attemptsInWindow` uses database time only:

    ```sql
    SELECT count(*) FROM authorizations a JOIN cards c ON c.id = a.card_id
    WHERE a.card_id = :cardId
      AND a.created_at > now() - interval '1 second' * :windowSeconds
      AND (c.velocity_since IS NULL OR a.created_at > c.velocity_since)
    ```

  - `freeze`: `UPDATE cards SET status = 'FROZEN' WHERE id = :id`
  - `unfreeze`: `UPDATE cards SET status = 'ACTIVE', velocity_since = now() WHERE id = :id RETURNING …`
  - In `decide`, add step 4 right after the frozen check:
    - `attempt = attemptsInWindow(card, window) + 1`.
    - If `attempt >= freezeAt`, call `cards.freeze(cardId)` and decline with `VELOCITY_FREEZE`.
    - Otherwise, if `attempt > maxAttempts`, decline with `VELOCITY_LIMIT`.
    - Velocity declines are stored like any other decline.

- [ ] **Step 5: Run the full suite**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`. The earlier multi-swipe tests use one swipe per card, so velocity doesn't affect them.

- [ ] **Step 6: Commit** with message `Add card-testing defense: per-card attempt limit, auto-freeze and admin unfreeze`.

---

### Task 6: Budget alerts, recorded exactly once

Spec §5 "Budget alerts" (Detection, Recording), test 10.

**Files:**
- Create: `db/migration/V3__alerts.sql`, `alert/BudgetThresholds.java`, `alert/AlertOutbox.java`, `alert/AlertController.java`
- Modify: `AuthorizationService`, `TestData`, `CardTestingTest`
- Test: `BudgetThresholdsTest.java` (a plain unit test), `BudgetAlertsTest.java`

**Interfaces:**
- Consumes: the `Reservation` from `TeamRepository.reserve`, and the freeze step from Task 5.
- Produces:

```java
final class BudgetThresholds { static List<Integer> crossed(long budgetMinor, long spentBeforeMinor, long spentAfterMinor); }
       // a subset of [80, 100], ascending
class AlertOutbox {
  void raiseBudgetCrossings(long teamId, long budgetMinor, long availableAfterMinor, long amountMinor, String networkAuthId);
  void raiseCardFrozen(long cardId, long teamId, String networkAuthId);
  List<AlertView> list();                       // ORDER BY id: created_at is the transaction's start, so it can tie or run out of order
  record AlertView(long id, String eventKey, String type, int attempts, String lastError,
                   OffsetDateTime createdAt, OffsetDateTime nextAttemptAt, OffsetDateTime deliveredAt) {}
}
HTTP:     GET /alerts → List<AlertView>
TestData: List<String> alertTypes(long teamId)   // alert types whose payload teamId matches, ORDER BY id
```

- [ ] **Step 1: Write the failing unit test** `BudgetThresholdsTest`

```java
assertThat(crossed(1_000_000, 700_000,   800_000)).containsExactly(80);        // landing exactly on 80% counts
assertThat(crossed(1_000_000, 800_000,   900_000)).isEmpty();                 // already past 80
assertThat(crossed(1_000_000, 790_000, 1_000_000)).containsExactly(80, 100);   // one swipe crosses both
assertThat(crossed(1_000_000, 900_000, 1_000_000)).containsExactly(100);
assertThat(crossed(1_000_000,       0,   799_999)).isEmpty();
assertThat(crossed(1_001, 800, 801)).containsExactly(80);                     // 80% of 1,001 is 800.8: no rounding
```

- [ ] **Step 2: Make it pass.** Run it and see it fail. Then implement `crossed` as the spec gives it, using `long`: spent before × 100 < t × budget ≤ spent after × 100. Run again and see it pass.

Run: `./mvnw test -Dtest=BudgetThresholdsTest`

- [ ] **Step 3: Write the failing integration tests**

`BudgetAlertsTest extends IntegrationTest` (spec test 10 and Review Focus 4):
- `burstRaisesEachThresholdOnce`:
  1. Run test 1's burst: a ₹10,000 team, 50 cards, 50 × ₹1,000 at once.
  2. `alertTypes(team)` → `["BUDGET_80", "BUDGET_100"]`.
  3. Reverse 3 approved swipes, so spend drops to 70%.
  4. Approve one ₹1,000 swipe, so spend is back at 80%.
  5. `alertTypes(team)` is still `["BUDGET_80", "BUDGET_100"]`.
  6. `GET /alerts` → `200`, and it includes event key `BUDGET_80:<team>`.
- `oneSwipeCanCrossBothThresholds`:
  1. Create a ₹10,000 team and a card with a ₹10,000 limit.
  2. Swipe ₹7,900 → no alerts.
  3. Swipe ₹2,100 → `["BUDGET_80", "BUDGET_100"]`.

In `CardTestingTest`, after the burst, `alertTypes(team)` → `["CARD_FROZEN"]`.

- [ ] **Step 4: Run them and see them fail**

Run: `./mvnw test -Dtest='BudgetAlertsTest,CardTestingTest'`
Expected: compilation failure.

- [ ] **Step 5: Write `V3__alerts.sql`**

```sql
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
```

- [ ] **Step 6: Implement**
  - **One insert per alert.** Each uses `INSERT … ON CONFLICT (event_key) DO NOTHING`. The payload is built in SQL with `jsonb_build_object`, so no JSON library is involved. If Postgres can't infer a parameter's type, cast it (`CAST(:teamId AS bigint)`).
  - **Budget alerts.**
    - Key `BUDGET_<t>:<teamId>`, type `BUDGET_<t>`.
    - Payload `{type, teamId, thresholdPercent, budgetMinor, availableMinor, networkAuthId}`.
    - spentBefore = budget − (availableAfter + amount); spentAfter = budget − availableAfter.
  - **Card-frozen alert.**
    - Key `CARD_FROZEN:<networkAuthId>`, type `CARD_FROZEN`.
    - Payload `{type, cardId, teamId, networkAuthId}`.
  - **In `decide`.**
    - After a successful `reserve`, call `alerts.raiseBudgetCrossings(…)`.
    - At the freeze, call `alerts.raiseCardFrozen(…)`.
    - Both run inside the swipe's transaction.
  - **`AlertController`** serves `GET /alerts` from `list()`.

- [ ] **Step 7: Run the full suite**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`.

- [ ] **Step 8: Commit** with message `Record budget and card-frozen alerts exactly once in a transactional outbox`.

---

### Task 7: Alert delivery

Spec §5 "Budget alerts" (Delivery, Guarantee), test 11.

**Files:**
- Create: `alert/AlertProperties.java`, `alert/AlertSender.java`
- Modify:
  - `AlertOutbox`
  - `SpendControlApplication`: add `@EnableScheduling`
  - `application.yml`, `application-local.yml`, `IntegrationTest`
- Test: `TestAlertReceiver.java`, `AlertBackoffTest.java` (a plain unit test), `AlertDeliveryTest.java`

**Interfaces:**
- Consumes: Task 6's `AlertOutbox` and `alerts` table.
- Produces:

```java
@ConfigurationProperties("spend.alerts") record AlertProperties(URI webhookUrl, Duration pollInterval, Duration backoffCap)
AlertOutbox: List<PendingAlert> due(int limit)   // undelivered, next_attempt_at <= now(), ORDER BY id; payload as text
             void markDelivered(long id)
             void markFailed(long id, String error, Duration retryIn)   // attempts + 1, last_error, next_attempt_at = now() + retryIn
             record PendingAlert(long id, String eventKey, String payload, int attempts) {}
AlertSender: @Scheduled(fixedDelayString = "${spend.alerts.poll-interval}") void sendDue()
             static Duration backoff(int attempts, Duration cap)        // 1 s × 2^(attempts − 1), capped
TestAlertReceiver (test, static): a JDK HttpServer on a free port, started once per JVM; its threads never keep the JVM alive.
             String url(); void setDown(boolean down) /* answers 503 while down */;
             int received(String key); int processed(String key)   // processed counts first sightings of an Idempotency-Key
IntegrationTest: @DynamicPropertySource sets spend.alerts.webhook-url to TestAlertReceiver.url()
```

- [ ] **Step 1: Write the failing unit test** `AlertBackoffTest`

```java
backoff(1, 60s) == 1s;  backoff(2, 60s) == 2s;  backoff(3, 60s) == 4s;  backoff(6, 60s) == 32s;
backoff(7, 60s) == 60s; backoff(1_000, 60s) == 60s   /* no overflow */;  backoff(3, 1s) == 1s
```

- [ ] **Step 2: Make it pass.** Run it and see it fail. Then implement `backoff`, clamping the exponent before shifting. Run again and see it pass.

Run: `./mvnw test -Dtest=AlertBackoffTest`

- [ ] **Step 3: Write the failing integration test** `AlertDeliveryTest extends IntegrationTest` (spec test 11)
  - `alertSurvivesAReceiverOutage`:
    1. `TestAlertReceiver.setDown(true)`.
    2. Approve ₹800 on a ₹1,000 team, which raises `BUDGET_80:<team>`.
    3. Await, with a 5 s limit, until that row has `attempts >= 2`, `delivered_at IS NULL` and `last_error` containing `503`.
    4. `setDown(false)`.
    5. Await, with a 5 s limit, until `delivered_at IS NOT NULL`.
    6. Assert `received(key) >= 1` and `processed(key) == 1`.
  - Reset `setDown(false)` in a `finally` block.

- [ ] **Step 4: Run it and see it fail**

Run: `./mvnw test -Dtest=AlertDeliveryTest`
Expected: FAIL. The await times out because nothing sends alerts yet.

- [ ] **Step 5: Implement**
  - `due`: `SELECT id, event_key, payload::text, attempts FROM alerts WHERE delivered_at IS NULL AND next_attempt_at <= now() ORDER BY id LIMIT :limit`.
  - `sendDue` takes up to 100 due alerts and posts each `payload` to `webhookUrl`:
    - It uses `java.net.http.HttpClient` with a 2 s connect timeout and a 2 s request timeout.
    - Each post carries `Content-Type: application/json` and `Idempotency-Key: <event_key>`.
    - A 2xx response → `markDelivered`.
    - Any other status or any exception → `markFailed(id, "HTTP <status>" or the exception text, backoff(attempts + 1, cap))`.
    - Every repository call is its own auto-committed statement.
    - One failing alert never stops the rest of the batch.
  - Add to `application.yml`: `spend.alerts: { webhook-url: http://localhost:9000/alerts, poll-interval: 1s, backoff-cap: 60s }`.
  - Add to `application-local.yml`: `spend.alerts: { poll-interval: 100ms, backoff-cap: 1s }`.

- [ ] **Step 6: Run the full suite**

Run: `./mvnw test`
Expected: `BUILD SUCCESS`. The sender now runs behind every integration test.

- [ ] **Step 7: Commit** with message `Deliver outbox alerts by webhook with backoff and an Idempotency-Key`.

---

### Task 8: One-command demo and README

Spec §7.

**Files:**
- Create: `Dockerfile`, `.dockerignore`, `compose.yaml`, `src/main/resources/db/seed/V100__demo_seed.sql`, `scripts/alert_receiver.py`, `scripts/Burst.java`, `scripts/demo.sh`, `README.md`

**Interfaces:**
- **`java scripts/Burst.java <baseUrl> <firstCardId> <cardCount> <swipes> <amountMinor>`**
  - Swipe `i` goes to card `firstCardId + i % cardCount`, with a fresh `networkAuthId` and mcc `5734`.
  - At most 50 swipes are in flight, released together from a start gate.
  - It prints one line per decision and reason with its count, then the elapsed time in ms and the swipes per second.
- **Seed data** (fixed ids, used by `demo.sh` and the README):

  | Team | Budget | Cards |
  |---|---|---|
  | 1 "Marketing" | ₹10,000 (`1_000_000`) | 1–50 ACTIVE with a ₹5,000 limit; 51 FROZEN; mcc `7995` (betting) blocked |
  | 2 "Engineering" | ₹50,000 | 52 ACTIVE (the card-testing card) |
  | 3 "Load test" | ₹10,00,000 (`100_000_000`) | 1001–3000 ACTIVE |

- **Compose services:**
  - `postgres`: `postgres:17-alpine`; database, user and password all `spend`; `pg_isready` healthcheck.
  - `app`:
    - `build: .`, port 8080, `depends_on` a healthy `postgres`.
    - `SPRING_PROFILES_ACTIVE=local`
    - `SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/spend`
    - `SPRING_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed`
    - `SPEND_ALERTS_WEBHOOK_URL=http://alert-receiver:9000/alerts`
  - `alert-receiver`: `python:3.13-alpine` running `python -u` on the mounted `scripts/alert_receiver.py`.

- [ ] **Step 1: Write the Dockerfile and `.dockerignore`**
  - The `Dockerfile` has two stages:
    - `eclipse-temurin:21-jdk` runs `./mvnw -B -q -DskipTests package`, with a BuildKit cache mount on `/root/.m2`.
    - `eclipse-temurin:21-jre` runs the jar.
  - `.dockerignore` lists `target/` and `.git/`.
- [ ] **Step 2: Write the seed migration**, using `generate_series` for the card ranges.
- [ ] **Step 3: Write `alert_receiver.py`**
  - A `ThreadingHTTPServer` on `0.0.0.0:9000`.
  - On each POST, read `Idempotency-Key`. The first time it sees a key, print `ALERT <key> <body>`. On a repeat, print `duplicate ignored <key>`. Always answer `200`.
- [ ] **Step 4: Write `Burst.java`** as specified above:
  - a fixed pool of `min(swipes, 50)` threads
  - a `CountDownLatch` start gate
  - one shared `HttpClient`
  - decisions and reasons read from each response with a regex
- [ ] **Step 5: Write `demo.sh`**, using `set -euo pipefail`. If `PAUSE=1` is set, it waits for Enter between sections (for recording). The sections, in order:
  1. **Fresh stack.** Run `docker compose down -v`, then `up --build -d`, then poll `GET /teams/1` until it answers.
  2. **Receiver down.** `docker compose stop alert-receiver`.
  3. **Demo 1.** Run `Burst … 1 50 50 100000`. Show `GET /teams/1`. Run a `psql` check (via `docker compose exec -T postgres`) that `budget − available` equals the sum of APPROVED amounts.
  4. **Demo 3.** Show `GET /alerts` twice, 2 s apart, with attempts rising. Run `docker compose start alert-receiver`, then poll `GET /alerts` once a second until no alert shows `"deliveredAt":null`, giving up after 20 s. A fixed wait isn't enough, because the JVM caches the stopped container's failed DNS lookup for 10 s. Show `GET /alerts` with the alerts delivered, then `docker compose logs --no-log-prefix alert-receiver`.
  5. **Demo 2.** Run `Burst … 52 1 30 1000`, then use `psql` to show card 52's status. Run the same poll, then `docker compose logs` to show the receiver's CARD_FROZEN line.
  6. **Throughput.** Run `Burst … 1001 2000 2000 10000`.
- [ ] **Step 6: Verify end to end**

Run: `./scripts/demo.sh`
Expected:
- **Demo 1:** `APPROVED 10`, `DECLINED BUDGET_EXCEEDED 40`, `"availableMinor":0`, and the balance check returns `t`.
- **Demo 3:** `BUDGET_80:1` and `BUDGET_100:1` stay undelivered with rising attempts while the receiver is down. Once it's back, both are delivered, and the receiver prints each exactly once.
- **Demo 2:** `APPROVED 5`, `DECLINED VELOCITY_LIMIT 4`, `DECLINED VELOCITY_FREEZE 1`, `DECLINED CARD_FROZEN 20`, card 52 `FROZEN`, and a `CARD_FROZEN` line from the receiver.
- **Throughput:** a swipes-per-second line.

Note the swipes per second and the machine (`sysctl -n machdep.cpu.brand_string`, `sysctl -n hw.memsize`) for the write-up.
- [ ] **Step 7: Write `README.md`**
  - What it is, in 2–3 lines.
  - How to run it: `./scripts/demo.sh`, or `docker compose up --build`. `./mvnw test` needs Docker.
  - The API, with `curl` examples against the seed data: frozen card 51, mcc 7995, and unfreezing card 52.
  - The design in brief:
    - the conditional update
    - insert-last idempotency
    - the one error rule and the deadline
    - the card lock and velocity
    - the outbox
  - The tests, mapped to the spec's numbers, and a link to the spec.

  Run every `curl` in it against the stack, then `docker compose down -v`.
- [ ] **Step 8: Commit** with message `Add Compose stack, demo seed, load client, demo script and README`.

---

### Task 9: Write-up

Spec §1 deliverables and §7.

**Files:**
- Create: `WRITEUP.md`
- Modify: `README.md` (add a link to the write-up)

- [ ] **Step 1: Draft `WRITEUP.md`.** At most 550 words, under five headings: Problem, Approach, Trade-offs, How I used AI tools, Next steps.
  - **Problem and Approach:** from spec §1, §4 and §5.
  - **Trade-offs:**
    - One team row caps per-team throughput. Give the Task 8 number and the machine it ran on. B (Redis) and C (a single writer per budget) are the scaling path.
    - Velocity false positives, such as several subscription renewals at once.
    - The deadline settings, and why the lock cap exists.
    - One line on choosing Java over the listed Go/Python/TS.
  - **How I used AI tools:** drafted from `docs/ai-notes.md`. Ayush rewrites it in his own voice.
  - **Next steps:**
    - spec §2 "Out"
    - hold expiry as the backstop for orphaned holds
    - stand-in approvals, which would need budgets that can go below zero
    - the after-commit assumption (spec §5, "What's left")
    - `FOR UPDATE SKIP LOCKED` for running several alert senders
- [ ] **Step 2: Verify**
  - `wc -w WRITEUP.md` is 550 or less.
  - All five headings are present.
  - The throughput number and the machine match Task 8's output exactly.
  - Nothing in it contradicts the README or the spec.
- [ ] **Step 3: Commit** with message `Add one-page write-up`. Then hand over to Ayush for his edit and the video. Merging `build` into `main` and pushing to GitHub both wait for his go-ahead.
