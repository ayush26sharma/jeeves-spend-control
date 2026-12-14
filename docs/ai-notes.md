# AI use log

One line per step: what the AI produced, what was checked by hand, and what got corrected. The write-up's
"How I used AI tools" section is drafted from this file.

- **Design (13 Dec).** Claude Code drafted the spec.
  - Two adversarial review rounds (devil's-advocate and naysayer) found gaps. These were fixed: a forced naive-race test, a deadline, one error rule, and a consistent team read.
  - Scope was cut back twice, to keep the design minimal.
- **Toolchain (13 Dec).** A timed smoke test passed in about 12 minutes: JDK 21, Docker Desktop, and one Testcontainers Postgres test.
- **Plan (13 Dec).** Checking the real jars, rather than trusting memory, found two problems. Both are fixed in the plan, each with a test.
  - Spring applies the transaction timeout per statement in whole seconds. So the deadline needs a Postgres `lock_timeout`.
  - Jackson 3 silently truncates `amountMinor: 10.5` to 10.
- **Plan review (13 Dec).** Probes in a scratch Boot 4.2 project confirmed the Boot 4 details. The review also found three problems in the plan:
  - a 10 s JVM DNS cache that would break the alert demo on camera
  - alert ordering by `created_at` that could flake
  - a wrong exception name

  It also added clock checkpoints and a cut order.
- **Task 1, skeleton and schema.** Claude Code generated the Boot 4.2 project and wrote `SchemaTest` first. It failed on the missing tables, then passed once `V1__core.sql` existed.
- **Task 2, authorize a swipe.** Claude Code wrote 13 tests first, then the code: the budget burst, the naive race, policy declines and the HTTP contract.
  - Verified: the burst approves exactly 10 of 50, and the naive version approves all 50.
  - Mutation check: flipping Jackson's float setting back makes the 10.5 test fail.
  - Corrected: a background security review flagged the demo database password in the production config. It moved to the local profile.
- **Task 3, error rule and deadline.**
  - Caught by TDD: the first version of the duplicate test passed before the fix, so it proved nothing. The copies weren't really racing while the connection pool was still filling. The test now holds the card row until all 10 copies queue behind it, and it failed with `DuplicateKeyException` before the fix.
  - Mutation check: with Postgres `lock_timeout` turned off, the two-lock deadline case takes 1.63 s and fails. With it on, the answer comes in about 0.3 s.
- **Task 4, reversals, reads, mixed load.** Claude Code wrote the reversal tests (including 404s for unknown ids) and a 300-operation mixed-load test first, then the code. While 16 threads ran swipes, duplicates and reversals, a poller read the team continuously, and no snapshot broke `budget − available = held`.
- **Task 5, card-testing defense.** Test first: 30 simultaneous ₹10 swipes on one card gave exactly 5 approved, 4 limited, 1 freeze and 20 frozen. Another card on the same team was unaffected, and an unfreeze let the next swipe through.
  - Caught by TDD: the unknown-card 404 test passed before the endpoint existed, because Spring also returns 404 for an unmapped path. The handler's 404 now carries "no such card", and the test checks for it.
- **Task 6, alerts recorded once.** Test first:
  - A unit test for the threshold math, including a budget where 80% isn't a whole number of paise.
  - The 50-swipe burst raises exactly one 80% and one 100% alert, and re-crossing 80% after three reversals raises nothing.
  - One swipe crossing both thresholds raises both.

  Alerts are written in the swipe's own transaction, with a unique key per event.
- **Task 7, alert delivery.** Test first: a unit test for the backoff (including an overflow guard), then a delivery test against a JDK test receiver switched to answer 503.
  - The alert stayed pending with rising attempts, then arrived once the receiver recovered, processed once by its Idempotency-Key.
  - The full suite of 34 tests runs in about 13 s.
- **Task 8, demo stack.** Claude Code wrote the Dockerfile, Compose file, seed, Python receiver, Java load client and `demo.sh`. The first end-to-end run passed in 39 s:
  - Demo 1: 10/40, ₹0 left, balance check true.
  - Demo 3: alerts retried while the receiver was down. They were delivered once, about 10 s after it restarted, which is the JVM DNS cache the plan review predicted.
  - Demo 2: 5/4/1/20, card frozen, alert delivered.
  - Throughput: 1,023 swipes/s through one team row on an Apple M5.

  Every README `curl` was run against a fresh stack.
- **Task 9, write-up.** Claude Code drafted `WRITEUP.md` from the spec, the measured numbers and this log. Fitting it into one page (549 words) took three passes.
- **Code reviews (13 Dec).** Two fresh-context Claude reviewers, one on the core and one on the whole branch, found two races the tests had missed. Both reproduced, each got a test that forces it, and both were fixed:
  - A reversal racing its swipe's commit could answer 200 without releasing money. The test forces it with a statement-level `pg_sleep` trigger.
  - Swipes that started before an unfreeze were never counted toward velocity: 15 approvals against a limit of 5. Fixed by stamping rows with `clock_timestamp()` under the card lock.

  The reviewers also caught overclaims in the docs (the deadline, "no deadlocks", the test count) and a 3 s stall in the demo.
- **PR reviews (14 Dec).** Two reviews of PR #1 were checked against the code before acting. Applied:
  - an unfreeze now locks the card before taking its timestamp (reproduced first: the next swipe after an unfreeze was frozen again);
  - `networkAuthId` is limited to a plain token (`acq/2026/001` used to be accepted and was then impossible to reverse);
  - a replay is answered from the row already read, and a real failure is logged with its stack trace;
  - tighter tests: the 60 s window, the 409 contract, the webhook payload, and alert rollback for duplicate copies;
  - the spec's reversal steps now match the code.
  - throughput re-measured on an idle machine at 1,600–2,000 swipes/s. The earlier 1,023 was measured while review agents were running their own tests in Docker.

  Optional hardening that the design doesn't need was declined.
- **Demo console (14 Dec).** Planned with Claude (design and build plan in `docs/superpowers/`) and built by Antigravity on `demo-console`.
  - The helper (`demo/Console.java`) runs in its own container on `:3000` outside the service so `src/main/java` and `src/test` stay untouched — no CORS, no demo-only endpoints, and no profile-gated `TRUNCATE` shipped inside the service jar.
  - Verified with `demo/smoke.sh`, a full 0–6 browser rehearsal at 1440×900 (and 1280×800 layout check), `./scripts/demo.sh`, and all 39 tests.
