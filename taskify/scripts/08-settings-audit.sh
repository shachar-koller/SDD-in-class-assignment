#!/usr/bin/env bash
# Scenario 8: settings change on every node, with a warning and an audit entry.
source "$(dirname "$0")/common.sh"

reset_settings() { ./dynamo config set --r 2 --w 2 >/dev/null 2>&1 || true; }
trap 'code=$?; reset_settings; (exit $code); restore' EXIT

step "Choosing R=1 and W=1"
output=$(./dynamo config set --r 1 --w 1 2>&1); echo "$output"
grep -qi "consisten\|R + W\|R+W" <<<"$output" || fail "There was no warning about weak consistency"
everywhere() { for n in 2 3 4 5; do ./dynamo logs --node "node$n" | grep "settings version" | tail -1 | grep -q "R=1 W=1" || return 1; done; }
wait_for 15 "the other four nodes learned it by gossip" everywhere

step "The audit trail"
./dynamo audit | tail -5
./dynamo audit | grep -q 'change settings {"r":1,"w":1}' || fail "The change is not in the audit trail"
pass "The change was announced, spread and recorded"
