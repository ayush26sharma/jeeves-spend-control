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

checks=("$@"); [[ ${#checks[@]} -eq 0 ]] && checks=($(declare -F | awk '{print $3}' | grep '^check_' ))
for c in "${checks[@]}"; do "$c"; done
[[ $fails -eq 0 ]] && echo "ALL GREEN" || { echo "$fails FAILED"; exit 1; }
