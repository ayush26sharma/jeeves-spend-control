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
