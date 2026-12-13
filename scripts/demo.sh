#!/usr/bin/env bash
# The three demos and the throughput run, against a fresh stack.
# Needs Docker and JDK 21 on the PATH. PAUSE=1 waits for Enter between sections (handy when recording).
set -euo pipefail
cd "$(dirname "$0")/.."
BASE=http://localhost:8080

section() {
  if [[ "${PAUSE:-}" == 1 ]]; then read -r -p "(Enter for the next section) "; fi
  printf '\n\033[1m== %s\033[0m\n' "$*"
}
burst() { java scripts/Burst.java "$BASE" "$@"; }
sql() { docker compose exec -T postgres psql -U spend -d spend -At -c "$1"; }
show_alerts() { curl -s "$BASE/alerts"; echo; }

# Poll rather than sleep: the JVM caches a stopped container's failed DNS lookup for 10 s.
wait_for_delivery() {
  for _ in $(seq 20); do
    body=$(curl -sf "$BASE/alerts" || true)
    # Done when there is at least one delivered alert and none still waiting (not on an empty list or an error).
    [[ "$body" == *'"deliveredAt":"'* && "$body" != *'"deliveredAt":null'* ]] && return 0
    sleep 1
  done
  echo "alerts still undelivered after 20 s" >&2
  return 1
}

section "Fresh stack: Postgres, the app (local profile) and the alert receiver"
docker compose down -v --remove-orphans >/dev/null 2>&1 || true
docker compose up --build -d
for _ in $(seq 120); do curl -sf "$BASE/teams/1" >/dev/null && break; sleep 1; done
curl -sf "$BASE/teams/1" >/dev/null || { echo "the app did not start; see: docker compose logs app" >&2; exit 1; }

section "The alert receiver goes down"
docker compose stop alert-receiver

section "Demo 1: 50 employees swipe ₹1,000 at the same moment against a ₹10,000 budget"
burst 1 50 50 100000
curl -s "$BASE/teams/1"; echo
echo "budget − available = sum of approved holds: $(sql "SELECT t.budget_minor - t.available_minor =
  (SELECT coalesce(sum(amount_minor), 0) FROM authorizations WHERE team_id = 1 AND status = 'APPROVED')
  FROM teams t WHERE t.id = 1")"

section "Demo 3: the 80% and 100% alerts wait and retry while the receiver is down"
show_alerts
sleep 2
show_alerts
docker compose start alert-receiver
wait_for_delivery
show_alerts
docker compose logs --no-log-prefix alert-receiver

section "Demo 2: 30 simultaneous ₹10 swipes on one card (card testing)"
burst 52 1 30 1000
echo "card 52 is now: $(sql "SELECT status FROM cards WHERE id = 52")"
wait_for_delivery
docker compose logs --no-log-prefix alert-receiver | grep CARD_FROZEN

section "Throughput: 2,000 swipes through one team row, one swipe per card"
burst 1001 2000 2000 10000
