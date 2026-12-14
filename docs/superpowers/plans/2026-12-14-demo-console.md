# Demo Console Implementation Plan

> **For agentic workers:** Implement this plan task-by-task, in order. Steps use checkbox (`- [ ]`) syntax for
> tracking. Each task starts with a failing check and ends green before you commit. Read the spec first.

**Goal:** A polished web console at `http://localhost:3000` that demonstrates the spend-control engine's guarantees
live, in six one-click stages, for the submission video and for reviewers.

**Architecture:** A new `console` container runs one single-file Java 21 program (`demo/Console.java`, the same
style as `scripts/Burst.java`). It serves a static site, forwards `/api/*` to the app and `/receiver/*` to the
alert receiver, fires concurrent bursts on real threads and streams results back as NDJSON, and resets the demo
data over JDBC. The alert receiver gains an on/off switch, an inbox and a reset. **Nothing under `src/` changes.**

**Tech Stack:** Java 21 (JDK only + pgjdbc 42.7.14 on the classpath, run by the source launcher), Python 3.13
standard library (receiver), plain HTML/CSS/ES modules (no build step, no framework), Docker Compose, bash + curl
smoke checks.

**Spec:** `docs/superpowers/specs/2026-12-14-demo-console-design.md` — read it before Task 1.

## Context for an executor new to this repo

- Repo: `~/jeeves-spend-control`. Java 21 / Spring Boot 4.2 / Postgres 17. The service is finished, reviewed and
  merged to `main` (39 tests green). Read `README.md` (API table) and `compose.yaml` first.
- Amounts are whole paise: `100000` = ₹1,000. Display with Indian grouping: ₹10,000 · ₹1,00,000 · ₹10,00,000.
- API (all on the app, port 8080; the console exposes them under `/api`):
  - `POST /authorizations` `{networkAuthId, cardId, amountMinor, merchantName, mcc}` →
    `200 {"networkAuthId","decision":"APPROVED|DECLINED","reason":null|"<REASON>"}`; `400` bad input; `409` id reused
    with different details. `networkAuthId` must match `[A-Za-z0-9._:-]{1,128}`, `mcc` must be 4 digits.
  - Decline reasons: `UNKNOWN_CARD, CARD_FROZEN, VELOCITY_LIMIT, VELOCITY_FREEZE, CATEGORY_BLOCKED,
    OVER_TRANSACTION_LIMIT, BUDGET_EXCEEDED, SYSTEM_ERROR`. Rule order: frozen → velocity → category → card limit →
    budget.
  - `POST /authorizations/{id}/reverse` → `200` stored authorization (`status` `REVERSED`), safe to repeat; a decline
    → `409`; unknown → `404`.
  - `GET /authorizations/{id}` → `{networkAuthId, cardId, teamId, amountMinor, merchantName, mcc, status,
    declineReason, createdAt, updatedAt}`.
  - `GET /teams/{id}` → `{id, name, budgetMinor, availableMinor, heldMinor}` (one SQL statement).
  - `POST /cards/{id}/unfreeze` → `200 {id, teamId, holderName, status, txnLimitMinor}`.
  - `GET /alerts` → `[{id, eventKey, type, attempts, lastError, createdAt, nextAttemptAt, deliveredAt}]` ordered by id.
  - Errors are RFC 9457 `application/problem+json`.
- Velocity: per card, attempts 1–5 in 60 s go on to the other rules, 6–9 are `VELOCITY_LIMIT`, the 10th is
  `VELOCITY_FREEZE` (card frozen + `CARD_FROZEN` alert), later ones `CARD_FROZEN`. Unfreeze restarts the count.
- Alerts: `BUDGET_80:<teamId>`, `BUDGET_100:<teamId>` once per team ever; `CARD_FROZEN:<networkAuthId>`. The sender
  posts to the webhook with header `Idempotency-Key: <eventKey>`, retries every ≤1 s in the `local` profile.
- Compose runs the app on the `local` profile with the seed in `src/main/resources/db/seed/`.

## Global Constraints

- **Do not modify anything under `src/main/java` or `src/test`, or `pom.xml`, `Dockerfile`, `application*.yml`,
  `V1–V3`, `V100`.** Verify at the end with `git diff --stat main -- src/main/java src/test pom.xml Dockerfile` → empty.
- The only new seed file is `src/main/resources/db/seed/V101__console_seed.sql` (Compose-only data).
- `scripts/demo.sh` must keep working unchanged (it stops the receiver container and greps its log for
  `CARD_FROZEN`, so keep the receiver's `ALERT <key> <body>` / `duplicate ignored <key>` log lines).
- No npm, no frontend build, no framework, no CDN JavaScript. Only Google Fonts CSS (Inter, JetBrains Mono) with
  system-font fallbacks.
- Every number on screen comes from a real response. No fake progress, no timers pretending to be results.
- Work on branch `demo-console` from `main`. Never `git add -A` or `git add .`: `REVIEW.md` and `docs/reviews/` are
  untracked on purpose and must stay out. Add files by path. Do not push unless the user asks.
- Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` only if the executor is Claude;
  otherwise use the executor's normal attribution.
- **Clock:** started ~06:00 IST Mon 14 Dec; the submission is due Tue 15 Dec 04:57 IST and the video still has to be
  recorded. If Task 4 isn't green by 14:00 IST, cut stage 6 (throughput stays in `demo.sh`), then shrink stage 0 to
  a title and three bullets.

## Review Focus

1. Re-running a stage without Reset (race on a drained team: 0 approved) → the page shows the honest result plus a
   "Reset to run this again from the start" hint, never a broken layout. (Task 4, step 4 manual check.)
2. Console started before the app is ready → `/api` answers `502 {"error":"app unreachable"}`, the page shows an
   "Engine starting…" banner and recovers by itself once polls succeed. (Task 2 smoke `check_bad_input`; Task 3
   manual check.)
3. Run pressed twice, or a keyboard `Enter` during a running burst → only one burst is fired; Run is disabled while
   running. (Task 4 manual check.)
4. Webhook left switched off when Reset is pressed → Reset turns it back on. (Task 1 smoke `check_receiver`.)
5. Bad burst parameters (`swipes=0`, `swipes=99999`, `firstCard=abc`) → `400`, nothing fired. (Task 2 smoke
   `check_bad_input`.)

---

## File structure

| File | Responsibility |
|---|---|
| `src/main/resources/db/seed/V101__console_seed.sql` | Teams 4–5 and cards 61–75 for stages 2, 4, 5 |
| `scripts/alert_receiver.py` (modify) | Webhook receiver + switch, inbox, reset |
| `demo/Console.java` | Static files, `/api` + `/receiver` forwarding, `/burst`, `/reset` |
| `demo/reset.sql` | Puts every table back to the seed state |
| `demo/Dockerfile` | JDK image + pgjdbc jar + the files above |
| `compose.yaml` (modify) | Adds the `console` service |
| `demo/smoke.sh` | The checks every task runs (needs the stack up) |
| `demo/site/index.html` | Page skeleton: nav rail, stage area, system bar |
| `demo/site/styles.css` | Design tokens and layout |
| `demo/site/lib.js` | `api`, `receiver`, `burst`, `reset`, formatting, DOM helper |
| `demo/site/app.js` | Shell: navigation, keyboard, system bar polling, banner |
| `demo/site/stages.js` | The seven stage definitions (0–6) |
| `README.md`, `docs/ai-notes.md` (modify) | How to open the console; one AI-notes line |

---

### Task 1: Demo data and a switchable receiver

**Files:**
- Create: `src/main/resources/db/seed/V101__console_seed.sql`
- Modify: `scripts/alert_receiver.py`
- Create: `demo/smoke.sh`

**Interfaces:**
- Produces (receiver, port 9000, all JSON):
  - `POST /alerts` — when up: as today (record first delivery per `Idempotency-Key`, count repeats), `200`.
    When down: `503`, nothing recorded, log `webhook down: 503 <key>`.
  - `GET /inbox` → `{"up": bool, "duplicates": int, "alerts": [{"key": str, "receivedAt": ISO-8601 UTC str,
    "body": <the posted JSON object>}]}` in arrival order.
  - `POST /down`, `POST /up` → `204`. `POST /reset` → clears inbox, seen keys and duplicates, sets up; `204`.
  - Any other path → `404`.
- Produces (data): team 4 "Sales" ₹20,000 with cards 61–70; team 5 "Operations" ₹1,00,000 with cards 71–75, card 75
  FROZEN, MCC 7995 blocked for team 5. All card limits ₹5,000 (`500000`).

- [ ] **Step 1: Branch**

```bash
cd ~/jeeves-spend-control && git checkout main && git pull --ff-only && git checkout -b demo-console
```

- [ ] **Step 2: Write `demo/smoke.sh` with helpers and the first two checks**

```bash
#!/usr/bin/env bash
# Live checks for the demo console. Needs the stack: docker compose up --build -d
# Usage: demo/smoke.sh [check ...]   (no args = all checks)
set -euo pipefail
cd "$(dirname "$0")/.."
APP=http://localhost:8080
CONSOLE=http://localhost:3000
fails=0
eq() { if [[ "$2" == "$3" ]]; then echo "  ok   $1"; else echo "  FAIL $1: expected [$3] got [$2]"; fails=$((fails+1)); fi; }
# rx METHOD PATH [KEY] [BODY] -> "STATUS BODY", talking to the receiver inside its container
rx() { docker compose exec -T alert-receiver python -c '
import sys, urllib.request, urllib.error
m, p = sys.argv[1], sys.argv[2]
key = sys.argv[3] if len(sys.argv) > 3 else None
body = sys.argv[4].encode() if len(sys.argv) > 4 else (b"" if m == "POST" else None)
req = urllib.request.Request("http://localhost:9000" + p, data=body, method=m)
if key: req.add_header("Idempotency-Key", key)
try:
    r = urllib.request.urlopen(req); print(r.status, r.read().decode())
except urllib.error.HTTPError as e:
    print(e.code, e.read().decode())' "$@"; }
sql() { docker compose exec -T postgres psql -U spend -d spend -At -c "$1"; }

check_seed() {
  echo "seed"
  eq "team 4 budget"  "$(sql 'SELECT budget_minor FROM teams WHERE id = 4')" "2000000"
  eq "team 5 budget"  "$(sql 'SELECT budget_minor FROM teams WHERE id = 5')" "10000000"
  eq "team 4 cards"   "$(sql "SELECT string_agg(id::text, ',' ORDER BY id) FROM cards WHERE team_id = 4")" "61,62,63,64,65,66,67,68,69,70"
  eq "card 75 frozen" "$(sql 'SELECT status FROM cards WHERE id = 75')" "FROZEN"
  eq "team 5 blocks 7995" "$(sql "SELECT count(*) FROM blocked_categories WHERE team_id = 5 AND mcc = '7995'")" "1"
}

check_receiver() {
  echo "receiver"
  rx POST /reset >/dev/null
  eq "post while up"      "$(rx POST /alerts smoke-1 '{"type":"TEST"}' | cut -d' ' -f1)" "200"
  eq "repeat is dropped"  "$(rx POST /alerts smoke-1 '{"type":"TEST"}' | cut -d' ' -f1)" "200"
  eq "inbox has one"      "$(rx GET /inbox | grep -o '"key"' | wc -l | tr -d ' ')" "1"
  eq "one duplicate"      "$(rx GET /inbox | grep -o '"duplicates": *[0-9]*' | grep -o '[0-9]*$')" "1"
  rx POST /down >/dev/null
  eq "post while down"    "$(rx POST /alerts smoke-2 '{"type":"TEST"}' | cut -d' ' -f1)" "503"
  eq "down not recorded"  "$(rx GET /inbox | grep -o '"key"' | wc -l | tr -d ' ')" "1"
  eq "inbox says down"    "$(rx GET /inbox | grep -o '"up": *[a-z]*' | grep -o '[a-z]*$')" "false"
  rx POST /reset >/dev/null
  eq "reset clears inbox" "$(rx GET /inbox | grep -o '"key"' | wc -l | tr -d ' ')" "0"
  eq "reset turns it up"  "$(rx GET /inbox | grep -o '"up": *[a-z]*' | grep -o '[a-z]*$')" "true"
}

checks=("$@"); [[ ${#checks[@]} -eq 0 ]] && checks=($(declare -F | awk '{print $3}' | grep '^check_' ))
for c in "${checks[@]}"; do "$c"; done
[[ $fails -eq 0 ]] && echo "ALL GREEN" || { echo "$fails FAILED"; exit 1; }
```

`chmod +x demo/smoke.sh`. Later tasks add `check_*` functions above the last three lines. Order of
auto-discovered checks is alphabetical; that is fine because every check resets what it needs.

- [ ] **Step 3: Run it to verify it fails**

Run: `docker compose down -v && docker compose up --build -d && sleep 25 && demo/smoke.sh check_seed check_receiver`
Expected: FAIL on every seed line (teams 4–5 don't exist) and on `inbox has one` (no `/inbox` yet).

- [ ] **Step 4: Write `V101__console_seed.sql`**

Header comment in the style of V100. Insert team 4 (`'Sales'`, 2000000, 2000000) and team 5 (`'Operations'`,
10000000, 10000000) with explicit ids; cards 61–70 for team 4 (`'Sales employee ' || g`, ACTIVE, 500000) via
`generate_series`; cards 71–74 for team 5 ACTIVE and 75 FROZEN, holder names 71 `'Retry demo card'`, 72
`'Cafe regular'`, 73 `'Casino visitor'`, 74 `'Laptop buyer'`, 75 `'Frozen ops card'`; `blocked_categories (5,
'7995')`; then the same two `setval` lines as V100.

- [ ] **Step 5: Extend `scripts/alert_receiver.py` to the interface above**

Keep it standard-library only and keep `ThreadingHTTPServer` on `0.0.0.0:9000`. Route `do_POST` on `self.path`
(`/alerts`, `/down`, `/up`, `/reset`) and add `do_GET` for `/inbox`. Shared state (`up`, `seen`, `inbox` list,
`duplicates`) guarded by the existing lock. Parse the alert body with `json.loads` for the inbox (store the raw
string if it isn't JSON). Keep the two existing log lines exactly. Update the module docstring to mention the
switch and inbox.

- [ ] **Step 6: Run it to verify it passes**

Run: `docker compose down -v && docker compose up --build -d && sleep 25 && demo/smoke.sh check_seed check_receiver`
Expected: every line `ok`, then `ALL GREEN`.
Also run `./scripts/demo.sh` once (no PAUSE). Expected: as before — demo 1 shows 10 approved / 40
`BUDGET_EXCEEDED`, demo 2 tally 5/4/1/20, receiver log lines `ALERT BUDGET_80:1 …`, `ALERT CARD_FROZEN:…`.

- [ ] **Step 7: Commit**

```bash
git add src/main/resources/db/seed/V101__console_seed.sql scripts/alert_receiver.py demo/smoke.sh
git commit -m "Demo console: seed teams 4-5, receiver switch, inbox and reset"
```

---

### Task 2: The console helper

**Files:**
- Create: `demo/Console.java`, `demo/reset.sql`, `demo/Dockerfile`, `demo/site/index.html` (placeholder
  `<h1>console</h1>`, replaced in Task 3)
- Modify: `compose.yaml`, `demo/smoke.sh`

**Interfaces:**
- Consumes: receiver `POST /reset` (Task 1).
- Produces (console, port 3000):
  - `GET /` → `site/index.html`; `GET /<name>` for files directly in `site/` with extensions `.html .css .js .svg
    .png .ico` → the file with the right `Content-Type` (`text/css; charset=utf-8`, `text/javascript; charset=utf-8`,
    `text/html; charset=utf-8`, `image/svg+xml`, `image/png`, `image/x-icon`). Any name containing `/` or `..`, or
    any other file → `404`. Static responses send `Cache-Control: no-store` (so edits show on refresh).
  - `GET|POST /api/<rest>[?query]` → same method, path, query and body to `APP_URL/<rest>`; answer with the app's
    status, `Content-Type` and body. App unreachable → `502 {"error":"app unreachable"}`.
  - `GET|POST /receiver/<rest>` → same to `RECEIVER_URL/<rest>`; unreachable → `502 {"error":"receiver unreachable"}`.
  - `POST /burst?firstCard=&cardCount=&swipes=&amount=[&mcc=5734][&merchant=Demo%20Merchant][&sameId=false]`
    → `200 application/x-ndjson`, streamed. First line `{"start":true,"swipes":N,"inFlight":P}` (plus
    `"networkAuthId":"…"` when `sameId=true`). Then one line per swipe **as it completes**:
    `{"i":<0-based>,"cardId":<id>,"networkAuthId":"…","status":<http status or 0 on error>,"ms":<latency>,"body":<the
    app's raw JSON body, or null>,"error":<null or "ExceptionName">}`. Last line
    `{"done":true,"swipes":N,"elapsedMs":E,"perSecond":R}`. Swipe `i` goes to card `firstCard + i % cardCount`.
    Ids are `"console-" + UUID` each, or one shared id when `sameId=true`. `P = min(swipes, 50)`. All requests wait
    on one `CountDownLatch` and are released together (copy the pattern from `scripts/Burst.java`).
    Validation: `firstCard, cardCount, swipes, amount` positive integers, `swipes ≤ 5000`, `mcc` 4 digits →
    otherwise `400 {"error":"<what is wrong>"}` and nothing is sent.
  - `POST /reset` → runs `reset.sql` in one transaction, then `POST RECEIVER_URL/reset`; `204`. Failure →
    `500 {"error":"<message>"}`.
  - Env: `APP_URL` (default `http://app:8080`), `RECEIVER_URL` (`http://alert-receiver:9000`), `DB_URL`
    (`jdbc:postgresql://postgres:5432/spend`), `DB_USER`/`DB_PASSWORD` (`spend`), `SITE_DIR` (`/demo/site`),
    `RESET_SQL` (`/demo/reset.sql`), `PORT` (`3000`).

- [ ] **Step 1: Add the failing checks to `demo/smoke.sh`**

```bash
burst() { curl -sN -X POST "$CONSOLE/burst?$1"; }
count() { grep -c "$1" || true; }
team_available() { curl -s "$CONSOLE/api/teams/$1" | grep -o '"availableMinor":[0-9]*' | cut -d: -f2; }

check_console() {
  echo "console"
  eq "page served"     "$(curl -s -o /dev/null -w '%{http_code}' $CONSOLE/)" "200"
  eq "no traversal"    "$(curl -s -o /dev/null -w '%{http_code}' --path-as-is $CONSOLE/../compose.yaml)" "404"
  eq "api forwarded"   "$(curl -s $CONSOLE/api/teams/1 | grep -o '"name":"[A-Za-z]*"')" '"name":"Marketing"'
  eq "api 404 kept"    "$(curl -s -o /dev/null -w '%{http_code}' $CONSOLE/api/teams/999999)" "404"
  eq "receiver fwd"    "$(curl -s $CONSOLE/receiver/inbox | grep -o '"up": *true' | wc -l | tr -d ' ')" "1"
}

check_bad_input() {
  echo "bad input"
  eq "swipes=0"      "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CONSOLE/burst?firstCard=1&cardCount=1&swipes=0&amount=100")" "400"
  eq "swipes=99999"  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CONSOLE/burst?firstCard=1&cardCount=1&swipes=99999&amount=100")" "400"
  eq "firstCard=abc" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CONSOLE/burst?firstCard=abc&cardCount=1&swipes=1&amount=100")" "400"
  eq "app down: 502" "$(docker compose stop app >/dev/null 2>&1; curl -s -o /dev/null -w '%{http_code}' $CONSOLE/api/teams/1; docker compose start app >/dev/null 2>&1)" "502"
  for _ in $(seq 60); do curl -sf $APP/teams/1 >/dev/null && break; sleep 1; done
}

check_race() {
  echo "race (stage 1)"
  curl -s -X POST $CONSOLE/reset >/dev/null
  out=$(burst "firstCard=1&cardCount=50&swipes=50&amount=100000")
  eq "50 answers"      "$(echo "$out" | count '"i":')" "50"
  eq "10 approved"     "$(echo "$out" | count '"decision":"APPROVED"')" "10"
  eq "40 over budget"  "$(echo "$out" | count '"reason":"BUDGET_EXCEEDED"')" "40"
  eq "nothing left"    "$(team_available 1)" "0"
  eq "done line"       "$(echo "$out" | tail -1 | count '"done":true')" "1"
  sleep 2
  eq "80% and 100% once" "$(curl -s $CONSOLE/api/alerts | grep -o '"eventKey":"BUDGET_[0-9]*:1"' | sort | tr '\n' ' ')" '"eventKey":"BUDGET_100:1" "eventKey":"BUDGET_80:1" '
}

check_retry() {
  echo "retry storm (stage 2)"
  curl -s -X POST $CONSOLE/reset >/dev/null
  out=$(burst "firstCard=71&cardCount=1&swipes=10&amount=250000&sameId=true")
  id=$(echo "$out" | head -1 | grep -o '"networkAuthId":"[^"]*"' | cut -d'"' -f4)
  eq "10 approved answers" "$(echo "$out" | count '"decision":"APPROVED"')" "10"
  eq "charged once"        "$(team_available 5)" "9750000"
  eq "one stored row"      "$(sql "SELECT count(*) FROM authorizations WHERE network_auth_id = '$id'")" "1"
  eq "changed amount: 409" "$(curl -s -o /dev/null -w '%{http_code}' -X POST $CONSOLE/api/authorizations -H 'Content-Type: application/json' -d "{\"networkAuthId\":\"$id\",\"cardId\":71,\"amountMinor\":900000,\"merchantName\":\"Demo Merchant\",\"mcc\":\"5734\"}")" "409"
}

check_cardtest() {
  echo "card testing (stage 3)"
  curl -s -X POST $CONSOLE/reset >/dev/null
  out=$(burst "firstCard=52&cardCount=1&swipes=30&amount=1000")
  eq "5 approved"     "$(echo "$out" | count '"decision":"APPROVED"')" "5"
  eq "4 velocity"     "$(echo "$out" | count '"reason":"VELOCITY_LIMIT"')" "4"
  eq "1 freeze"       "$(echo "$out" | count '"reason":"VELOCITY_FREEZE"')" "1"
  eq "20 frozen"      "$(echo "$out" | count '"reason":"CARD_FROZEN"')" "20"
  sleep 2
  eq "alert received" "$(curl -s $CONSOLE/receiver/inbox | count 'CARD_FROZEN')" "1"
  eq "unfreeze"       "$(curl -s -X POST $CONSOLE/api/cards/52/unfreeze | grep -o '"status":"[A-Z]*"')" '"status":"ACTIVE"'
  eq "swipe works"    "$(burst 'firstCard=52&cardCount=1&swipes=1&amount=1000' | count '"decision":"APPROVED"')" "1"
}

check_webhook() {
  echo "webhook outage (stage 4)"
  curl -s -X POST $CONSOLE/reset >/dev/null
  curl -s -X POST $CONSOLE/receiver/down >/dev/null
  out=$(burst "firstCard=61&cardCount=10&swipes=10&amount=200000")
  eq "10 approved"        "$(echo "$out" | count '"decision":"APPROVED"')" "10"
  sleep 3
  eq "retrying with 503"  "$(curl -s $CONSOLE/api/alerts | count 'HTTP 503')" "1"
  eq "nothing delivered"  "$(curl -s $CONSOLE/receiver/inbox | grep -o '"key"' | wc -l | tr -d ' ')" "0"
  curl -s -X POST $CONSOLE/receiver/up >/dev/null
  sleep 3
  eq "both delivered"     "$(curl -s $CONSOLE/receiver/inbox | grep -o '"key": *"BUDGET_[0-9]*:4"' | wc -l | tr -d ' ')" "2"
  eq "none pending"       "$(curl -s $CONSOLE/api/alerts | count '"deliveredAt":null')" "0"
}
```

Note: `count 'HTTP 503'` counts lines; `/api/alerts` is one line, so `1` means "at least one alert shows `HTTP 503`".

- [ ] **Step 2: Run to verify they fail**

Run: `demo/smoke.sh check_console check_bad_input check_race`
Expected: FAIL (connection refused on :3000 — there is no console yet).

- [ ] **Step 3: Write `demo/reset.sql`**

```sql
-- Puts the demo back to the seed state. Run by the console's Reset, in one transaction.
TRUNCATE alerts, authorizations RESTART IDENTITY;
UPDATE teams SET available_minor = budget_minor;
UPDATE cards SET status = CASE WHEN id IN (51, 75) THEN 'FROZEN' ELSE 'ACTIVE' END, velocity_since = NULL;
```

- [ ] **Step 4: Write `demo/Console.java` to the interface above**

One public class `Console` with `main`. `com.sun.net.httpserver.HttpServer` with
`Executors.newVirtualThreadPerTaskExecutor()` (so polling isn't blocked by a burst). One shared
`HttpClient` (HTTP/1.1, 5 s connect timeout, 5 s request timeout). Streaming: `sendResponseHeaders(200, 0)`
(chunked), write each line + `\n`, `flush()`. Write burst lines from one place under a lock so lines never
interleave. Burst workers: `Executors.newFixedThreadPool(P)` as in `Burst.java`. JSON is built with string
formatting — the app's body is embedded raw (it is already JSON); escape the `error` string. Reset: JDBC
`DriverManager.getConnection`, `setAutoCommit(false)`, `Statement.execute(<whole file>)`, `commit()`. Print one
startup line: `console on :3000 → app <APP_URL>, receiver <RECEIVER_URL>`. Keep it under ~250 lines; a short doc
comment at the top saying what it is and that it is demo tooling outside the service.

- [ ] **Step 5: Write `demo/Dockerfile` and the compose service**

```dockerfile
FROM eclipse-temurin:21-jdk
ADD https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.14/postgresql-42.7.14.jar /opt/pgjdbc.jar
COPY Console.java reset.sql /demo/
COPY site /demo/site
EXPOSE 3000
ENTRYPOINT ["java", "-cp", "/opt/pgjdbc.jar", "/demo/Console.java"]
```

In `compose.yaml` add, after `alert-receiver`:

```yaml
  console:                        # the demo web console: http://localhost:3000
    build: demo
    ports:
      - "3000:3000"
    environment:
      DB_PASSWORD: spend            # demo-only database, as above
    volumes:
      - ./demo:/demo:ro             # edit the site and refresh; restart the container for Console.java changes
    depends_on:
      - app
      - alert-receiver
```

Update the compose header comment to mention the console.

- [ ] **Step 6: Run to verify they pass**

Run: `docker compose up --build -d && sleep 25 && demo/smoke.sh`
Expected: every check `ok`, `ALL GREEN` (seed, receiver, console, bad input, race, retry, card testing, webhook).
Run it a second time immediately. Expected: `ALL GREEN` again (each check resets).

- [ ] **Step 7: Commit**

```bash
git add demo/Console.java demo/reset.sql demo/Dockerfile demo/site/index.html demo/smoke.sh compose.yaml
git commit -m "Demo console helper: static site, API forwarding, bursts, reset"
```

---

### Task 3: Site shell, story stage and system bar

**Files:**
- Create: `demo/site/styles.css`, `demo/site/lib.js`, `demo/site/app.js`, `demo/site/stages.js`
- Modify: `demo/site/index.html`

**Interfaces:**
- Consumes: Task 2's `/api`, `/receiver`, `/burst`, `/reset`.
- Produces (`lib.js`, ES module exports):
  - `api(method: string, path: string, body?: object) → Promise<{status:number, body:any, ms:number}>` — fetches
    `/api${path}`, JSON in/out, records the exchange for the wire panel via `onWire`.
  - `receiver(method, path) → Promise<{status, body}>` — `/receiver${path}`.
  - `burst(params: {firstCard, cardCount, swipes, amount, mcc?, merchant?, sameId?}, onLine: (line) => void)
    → Promise<doneLine>` — POSTs `/burst?…`, reads `response.body.getReader()`, splits on `\n`, `JSON.parse`s each
    line, calls `onLine` for every line (start, swipe lines, done), resolves with the done line.
  - `reset() → Promise<void>` — `POST /reset`, throws on non-204.
  - `rupees(minor: number) → string` — `₹` + `Intl.NumberFormat('en-IN')` of whole rupees; show paise only if
    non-zero (`₹10.50`).
  - `el(tag: string, attrs?: object, ...children) → HTMLElement` — tiny DOM builder (`class`, `text`, `on*`).
  - `onWire(fn: ({method, path, status, ms, request, response}) => void)` — subscribe to exchanges.
- Produces (`stages.js`): `export const stages` — array of 7 objects
  `{key: '0'..'6', title, kicker, teamId: number|null, render(root: HTMLElement): void, run?(): Promise<void>}`.
  Task 3 fills stage 0 and stubs 1–6 (`title` + "coming next").
- Produces (`app.js`): mounts nav, current stage, system bar; exposes nothing.

- [ ] **Step 1: Write the manual acceptance checklist for this task** (in the commit message body later)

Open `http://localhost:3000` at 1440×900 and check:
1. Left rail lists `0 Story … 6 Throughput`; the current one is highlighted; `→`, `←`, `0`–`6` switch stages and
   update `location.hash` (`#2`), so a refresh stays on the stage.
2. Stage 0 shows: title "Card spend control", one-line problem ("Many cards share one team budget. Swipes arrive at
   the same moment, the network retries, and fraudsters test stolen cards."), the three guarantees as three cards
   (*Never over budget* · *Stops card testing* · *Each alert exactly once*), and a request-path diagram:
   `Network → POST /authorizations → lock card → lock team → checks → reserve (conditional UPDATE) → insert row →
   commit` with an `alerts outbox → sender → webhook` branch.
3. The system bar shows team 1 (stage 0 shows team 1): `Available ₹10,000 of ₹10,000 · Held ₹0 · budget − available
   = held ✓`, an outbox list ("No alerts yet"), and `Webhook ● up · inbox 0`, refreshing every 500 ms.
4. A **Reset** button top-right (and key `R`) calls `reset()`, then shows a short toast "Back to the seed data".
5. `docker compose stop app` → within a second an amber banner "Engine starting… (the console can't reach the app)";
   `docker compose start app` → the banner disappears by itself.
6. No horizontal scroll at 1280×800; text never overlaps.

- [ ] **Step 2: Verify it fails**

Open `http://localhost:3000`. Expected: the Task 2 placeholder `console`, so every item fails.

- [ ] **Step 3: Write `styles.css`**

Tokens on `:root` (use these exact values):

```css
--bg:#0b0d10; --surface:#12161b; --surface-2:#181d24; --line:#232b35; --text:#e8edf2; --muted:#8b97a5;
--accent:#7aa2ff; --ok:#3ddc97; --bad:#ff6b5e; --warn:#f5b942;
--font:'Inter',system-ui,-apple-system,'Segoe UI',sans-serif; --mono:'JetBrains Mono',ui-monospace,'SF Mono',Menlo,monospace;
--radius:10px;
```

Layout: CSS grid — left rail 220 px, stage area fluid, system bar 120 px fixed at the bottom. Amounts, ids and JSON
in `--mono` with `font-variant-numeric: tabular-nums`. Stage headline numbers 48–64 px. Tiles: 28 px squares,
`--surface-2` until answered, then `--ok` / `--bad` / `--warn`; a 180 ms fade+scale on arrival, disabled under
`prefers-reduced-motion`. `body` has an explicit background.

- [ ] **Step 4: Write `index.html`, `lib.js`, `app.js` and stage 0 in `stages.js`**

`index.html`: `<link>` to Google Fonts Inter (400, 500, 600, 700) and JetBrains Mono (400, 600), `styles.css`,
`<script type="module" src="app.js">`, title "Spend control — live". `app.js` polls every 500 ms:
`GET /api/teams/{currentStage.teamId ?? 1}`, `GET /api/alerts`, `GET /receiver/inbox`, with `Promise.allSettled` so
one failure doesn't stop the others; any `502` or network error shows the banner, success hides it. The budget check
shows ✓ when `budgetMinor − availableMinor === heldMinor`, otherwise a red ✗ with both numbers.
Outbox list: newest five, each `type · eventKey · attempts · lastError (muted) · delivered ✓/pending`.

- [ ] **Step 5: Verify it passes**

Walk the six checklist items. Expected: all pass. Run `demo/smoke.sh check_console`. Expected: `ALL GREEN`.

- [ ] **Step 6: Commit**

```bash
git add demo/site/index.html demo/site/styles.css demo/site/lib.js demo/site/app.js demo/site/stages.js
git commit -m "Demo console: page shell, story stage, live system bar"
```

---

### Task 4: Stages 1–3 (budget race, retry storm, card testing)

**Files:**
- Modify: `demo/site/stages.js` (and `styles.css` for stage-specific styles)

**Interfaces:**
- Consumes: `api`, `burst`, `receiver`, `rupees`, `el` from `lib.js`; the stage object shape from Task 3.

Every stage has the same frame: kicker (`Stage 1`), title, one-sentence setup, a **Run** button (disabled while
running; `Enter` triggers it), the live visual, a results row of big numbers, a **Why it holds** strip (one line of
plain English + one mono line of SQL or rule) and **Proven by** (test class names), and a collapsible wire panel
showing the last request/response JSON. After a run, if the result shows the stage already ran (stage 1: 0 approved;
stage 3: 0 approved), show the hint "Reset to run this again from the start".

- [ ] **Step 1: Write the manual acceptance checklist** (each run starts after Reset)

1. **Stage 1 · Budget race** (`teamId: 1`). Setup: "50 Marketing employees swipe ₹1,000 at the same moment. The
   team budget is ₹10,000." Run = `burst({firstCard:1, cardCount:50, swipes:50, amount:100000})`. A 10×5 tile grid,
   each tile filling in the order answers arrive, green APPROVED / coral BUDGET_EXCEEDED; hovering a tile shows card,
   decision, reason, ms. Results: `10 approved · 40 declined · ₹0 left · 0 overspent`. Why: "Each swipe checks and
   deducts in one statement; Postgres makes swipes on one team take turns." / `UPDATE teams SET available_minor =
   available_minor - :amount WHERE id = :team AND available_minor >= :amount`. Callout: "A naive read-then-write
   approved all 50 — ₹50,000 on a ₹10,000 budget (BudgetRaceTest, test 6)." Proven by: `BudgetRaceTest`,
   `MixedLoadTest`. The system bar shows BUDGET_80 and BUDGET_100 for team 1 appear once each.
2. **Stage 2 · Retry storm** (`teamId: 5`). Setup: "The network times out and sends the same swipe 10 times at
   once." Run = `burst({firstCard:71, cardCount:1, swipes:10, amount:250000, sameId:true})`, then
   `api('GET', '/authorizations/<id>')`, then a second button **Reuse the id for ₹9,000** =
   `api('POST','/authorizations', {same id, cardId:71, amountMinor:900000, merchantName:'Demo Merchant', mcc:'5734'})`.
   Visual: 10 arrows/rows converging on one ledger row card showing the stored authorization. Results:
   `10 answers · 1 identical decision · 1 row · ₹2,500 held`; the reuse shows `409 Conflict` with the problem
   `detail`. Why: "The row is keyed by the network's id and inserted last; a copy that loses the race rolls back,
   money included, and answers from the stored row." / `network_auth_id text PRIMARY KEY`. Proven by:
   `DuplicateSwipeTest`, `SwipeApiTest`.
3. **Stage 3 · Card testing** (`teamId: 2`). Setup: "A fraudster tests a stolen card with 30 ₹10 swipes at once."
   Run = `burst({firstCard:52, cardCount:1, swipes:30, amount:1000})`. Visual: a row of 30 attempt markers in
   answer order, labelled 1–30, coloured approved / amber VELOCITY_LIMIT / bright coral VELOCITY_FREEZE (marked with
   a snowflake ❄) / muted coral CARD_FROZEN; a card badge flipping ACTIVE → FROZEN. Results: `5 · 4 · 1 · 20`
   labelled approved / slowed / froze / refused. The CARD_FROZEN alert appears in the system bar's outbox and inbox.
   Then **Unfreeze card 52** → `api('POST','/cards/52/unfreeze')` → badge ACTIVE, then **Try one swipe** →
   `burst({firstCard:52, cardCount:1, swipes:1, amount:1000})` → APPROVED. Why: "Each swipe locks its card first, so
   counting the card's last 60 s of attempts is exact." / `attempts 1–5 → rules · 6–9 → VELOCITY_LIMIT · 10th →
   freeze + alert`. Proven by: `CardTestingTest`.
4. Running stage 1 twice without Reset shows `0 approved · 50 declined` and the Reset hint, layout intact.
5. Pressing Run twice fast fires one burst (check `docker compose logs console` or the tile count = 50).

- [ ] **Step 2: Verify it fails**

Open `#1`, `#2`, `#3`. Expected: "coming next" stubs.

- [ ] **Step 3: Implement stages 1–3 in `stages.js`**

- [ ] **Step 4: Verify it passes**

Reset, then walk items 1–5. Then `demo/smoke.sh check_race check_retry check_cardtest`. Expected: `ALL GREEN`.
Take a 1440×900 screenshot of each stage after its run and look at it as a viewer would: legible, nothing clipped.

- [ ] **Step 5: Commit**

```bash
git add demo/site/stages.js demo/site/styles.css
git commit -m "Demo console: budget race, retry storm and card testing stages"
```

---

### Task 5: Stages 4–6 (webhook outage, swipe terminal, throughput)

**Files:**
- Modify: `demo/site/stages.js`, `demo/site/styles.css`

**Interfaces:**
- Consumes: as Task 4.

- [ ] **Step 1: Write the manual acceptance checklist** (after Reset)

1. **Stage 4 · Webhook outage** (`teamId: 4`). Setup: "The customer's webhook goes down just as Sales spends its
   whole ₹20,000 budget." A big switch **Webhook: up/down** (`receiver('POST','/down'|'/up')`, state read from the
   inbox poll). Run = `burst({firstCard:61, cardCount:10, swipes:10, amount:200000})` (presenter switches the
   webhook down first; if it is up when Run is pressed, show a one-line nudge "Switch the webhook off first to see
   retries", but still allow the run). Visual: two outbox cards for team 4, BUDGET_80 and BUDGET_100, each showing
   attempts counting up live, `lastError` (`HTTP 503`), and next attempt time; when switched up they turn green with
   `delivered` and the receiver inbox panel shows each once with its `Idempotency-Key` and payload. Results:
   `2 alerts · N attempts · delivered once each · 0 duplicates processed`. Why: "The alert row is written in the
   swipe's own transaction, with a unique key; a sender retries with backoff and sends an Idempotency-Key." /
   `event_key text NOT NULL UNIQUE · INSERT … ON CONFLICT (event_key) DO NOTHING`. Proven by: `BudgetAlertsTest`,
   `AlertDeliveryTest`, `AlertBackoffTest`.
2. **Stage 5 · Swipe terminal** (`teamId: 5`). Five preset buttons, each one `api('POST','/authorizations', …)` with
   a fresh id (`term-` + `crypto.randomUUID()`):
   Cafe ₹500 card 72 mcc 5814 → APPROVED · Casino ₹500 card 73 mcc 7995 → CATEGORY_BLOCKED · Laptop ₹6,000 card 74
   mcc 5732 → OVER_TRANSACTION_LIMIT · Frozen card ₹500 card 75 mcc 5814 → CARD_FROZEN · Unknown card ₹500 card
   999999 mcc 5814 → UNKNOWN_CARD. Each result is appended to a receipt list (merchant, amount, card, decision chip,
   reason, ms). Each row has **Reverse**: on an APPROVED row → REVERSED and team 5's available goes back up by that
   amount; pressing it again → same 200 REVERSED ("safe to repeat"); on a DECLINED row → `409` shown inline with the
   problem `detail`. Why: "Rules run in a fixed order — frozen, velocity, category, card limit, budget — and the
   first one that fails names the decline." Proven by: `PolicyDeclineTest`, `ReversalTest`. Small note under the
   buttons: "More than 5 swipes on one card within 60 s trips the card-testing rule — that's stage 3."
3. **Stage 6 · Throughput** (`teamId: 3`). Setup: "2,000 swipes through one team row, 50 in flight, one swipe per
   card." Run = `burst({firstCard:1001, cardCount:2000, swipes:2000, amount:10000})`. Visual: a counter climbing
   with answers, a 40×50 tile wall filling in, then a big `N swipes/s` from the done line and the tally (all
   APPROVED expected). Caption: "Measured on this machine, now. The README's figure is 1,600–2,000/s on an idle
   Apple M5; different teams don't contend." Proven by: `scripts/Burst.java` / `demo.sh`.
4. Stage 4 after a Reset that happened while the webhook was down: the switch shows **up** (Reset turned it on).

- [ ] **Step 2: Verify it fails**

Open `#4`, `#5`, `#6`. Expected: stubs.

- [ ] **Step 3: Implement stages 4–6**

Stage 6 must not create 2,000 DOM nodes with per-tile listeners; render tiles as one `<canvas>` or as plain
`<i>` elements updated in a `requestAnimationFrame` batch.

- [ ] **Step 4: Verify it passes**

Walk items 1–4. Run `demo/smoke.sh`. Expected: `ALL GREEN`. Screenshot each stage at 1440×900 and check legibility.

- [ ] **Step 5: Commit**

```bash
git add demo/site/stages.js demo/site/styles.css
git commit -m "Demo console: webhook outage, swipe terminal and throughput stages"
```

---

### Task 6: Docs and the final check

**Files:**
- Modify: `README.md`, `docs/ai-notes.md`

- [ ] **Step 1: README**

In "Run it", add a first row: `| The live demo console | docker compose up --build, then open http://localhost:3000 |`.
Add a short "Demo console" section after "Run it": the six stages in one line each, that **Reset** puts the seed
data back (and turns the webhook on), that the console is demo tooling in `demo/` outside the service (it calls only
the public API, plus a SQL reset of the demo database), and `demo/smoke.sh` for the live checks. Keep the existing
`docker compose down -v` sentence.

- [ ] **Step 2: AI notes**

Append one entry to `docs/ai-notes.md` in its existing style: the console was planned with Claude (design + plan in
`docs/superpowers/`), built by the executor, and why the helper lives outside the service.

- [ ] **Step 3: Full verification**

```bash
git diff --stat main -- src/main/java src/test pom.xml Dockerfile src/main/resources/application.yml src/main/resources/application-local.yml
```
Expected: no output.

```bash
./mvnw -q test 2>&1 | tail -5
```
Expected: `Tests run: 39, Failures: 0, Errors: 0` (BUILD SUCCESS). V101 is not on the test classpath's Flyway
locations, so tests are unaffected.

```bash
docker compose down -v && docker compose up --build -d && sleep 30 && demo/smoke.sh && ./scripts/demo.sh
```
Expected: `ALL GREEN`, then demo.sh's usual output (10/40, 5/4/1/20, alerts delivered once, a swipes/s line).

Then a full browser rehearsal at 1440×900: Reset → stages 0 to 6 in order, each run once. Expected: every result
matches the checklists in Tasks 4–5 with no console errors in DevTools.

- [ ] **Step 4: Commit**

```bash
git add README.md docs/ai-notes.md
git commit -m "Document the demo console"
git status --short   # expect only: ?? REVIEW.md  ?? docs/reviews/
```

Do not push or open a PR; tell the user it is ready on branch `demo-console`.
