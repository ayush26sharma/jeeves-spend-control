# Demo console — design

## Why

The video (~5 min) and the Jeeves reviewers need to *see* the engine's guarantees: no overspending under a race,
safe retries, card-testing defense, alerts exactly once through a webhook outage. Today that lives in a terminal
script (`scripts/demo.sh`). A polished web console with one stage per guarantee makes the live-demo part of the
video short, clear and convincing, and lets a reviewer reproduce it with one command.

## Goals

- One `docker compose up --build`, then open `http://localhost:3000`.
- Six stages plus an opening story screen, each one runnable with a single click and re-runnable after **Reset**.
- Every number on screen comes from a real API response or a real database row. No simulated animation.
- Real concurrency: bursts are fired by a server-side helper (50 in flight, released from a latch), not by the
  browser, which only opens 6 connections per host.
- Looks deliberate and calm on a 1440×900 screen recording; still usable at 1280×800.

## Non-goals and anti-goals

- **No change to anything under `src/`.** The reviewed, merged service stays byte-for-byte the same. No CORS, no
  demo endpoints, no `@Profile` beans. (The spec already rejected a demo-only endpoint behind a profile.)
- No naive read-then-write comparison and no "hold a row lock" button. The naive result is shown as a one-line
  callout citing test 6; the deadline is cited as `DeadlineTest`. (Compose runs the `local` profile with 5 s
  timeouts, so a live lock demo would show 5 s, contradicting the production 0.3–0.6 s.)
- No frontend build step, no framework, no npm.
- Not a product UI for real users: no auth, no create-team forms.

## Approaches considered

1. **Helper inside the app, `@Profile("local")` `/demo/*`** — rejected: a `TRUNCATE` endpoint would ship in the
   production jar one env var away from live; the 10 integration-test classes run on `local` so it loads in all of
   them; it reverses the spec's earlier cut.
2. **Spare fixtures, no reset** (seed pools, page takes the next unused team) — rejected: Reset is simpler and
   makes every take identical.
3. **Chosen: a separate `console` container next to the app.** A single-file Java 21 program (same style as
   `scripts/Burst.java`) serves the static page, forwards `/api/*` to the app, fires bursts on real threads and
   resets the data over JDBC. The alert receiver gains an on/off switch, an inbox and its own reset.

## Architecture

```
browser ──► console :3000  ── /api/*      ──► app :8080   (existing API, unchanged)
                           ── /receiver/* ──► alert-receiver :9000 (inbox, up/down, reset)
                           ── /burst      ──► app :8080 × N threads (NDJSON stream back)
                           ── /reset      ──► postgres (reset.sql) + receiver /reset
app ── alerts webhook ──► alert-receiver :9000/alerts
```

Reset must clear the receiver too: after a reset the app raises `BUDGET_80:1` again with the same
Idempotency-Key, and a receiver that still remembers it would drop the alert as a duplicate.

## Demo data

Existing seed (`V100`) stays. A new seed file `V101__console_seed.sql` (loaded only by Compose) adds:
- Team 4 "Sales", ₹20,000, cards 61–70 — the webhook-outage stage.
- Team 5 "Operations", ₹1,00,000, cards 71–75 (75 is FROZEN), blocks MCC 7995 — the retry and terminal stages.

## Stages

| # | Stage | What happens | Proof shown |
|---|---|---|---|
| 0 | Story | Problem, the three guarantees, the request path diagram | — |
| 1 | Budget race | 50 swipes × ₹1,000, cards 1–50, team 1 (₹10,000), released together | 10 approved, 40 BUDGET_EXCEEDED, ₹0 left, budget − available = held ✓; BUDGET_80/100 raised once; callout "a naive read-then-write approved all 50 — BudgetRaceTest" |
| 2 | Retry storm | The same `networkAuthId` sent 10× at once (card 71, ₹2,500); then reused with ₹9,000 | 10 identical answers, one stored row, team 5 held ₹2,500; then 409 |
| 3 | Card testing | 30 × ₹10 on card 52 at once; then Unfreeze; then one swipe | 5 approved / 4 VELOCITY_LIMIT / 1 VELOCITY_FREEZE / 20 CARD_FROZEN; CARD_FROZEN alert in the inbox; after unfreeze, APPROVED |
| 4 | Webhook outage | Switch webhook off; 10 × ₹2,000 on cards 61–70 (team 4) at once; watch retries; switch on | BUDGET_80 and BUDGET_100 attempts climb with `HTTP 503`; after "on", each delivered once, inbox shows 2 |
| 5 | Swipe terminal | Preset swipes: Cafe (72) / Casino 7995 (73) / Laptop ₹6,000 (74) / frozen card (75) / unknown card; Reverse buttons | APPROVED / CATEGORY_BLOCKED / OVER_TRANSACTION_LIMIT / CARD_FROZEN / UNKNOWN_CARD; reverse restores budget, repeat reverse same 200, reverse a decline → 409 |
| 6 | Throughput | 2,000 × ₹100, cards 1001–3000, team 3, 50 in flight | swipes/s and the outcome tally |

A **system bar** at the bottom polls every 500 ms: the current stage's team (budget gauge with the
`budget − available = held` check), the alert outbox (`GET /alerts`) and the receiver (up/down, inbox count).
A **wire panel** in each stage shows the raw JSON of the latest request and response.

## Look

Dark, calm "operations console": near-black surfaces, one cool accent, green for approved, coral for declined,
amber for pending/retrying. Inter for text, JetBrains Mono for amounts, ids and JSON (Google Fonts, with system
fallbacks so it works offline). Big tabular numerals. Tiles fade in as each real response arrives. Honour
`prefers-reduced-motion`. Keyboard: `←`/`→` or `0`–`6` switch stages, `Enter` runs the stage, `R` resets.

## Left to the builder

Exact spacing, copy polish within the stated facts, the diagram's drawing (inline SVG or CSS boxes).
