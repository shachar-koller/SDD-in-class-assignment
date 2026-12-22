#!/usr/bin/env bash
# Scenario 7: a node joins, takes over keys, and leaves again without losing any.
source "$(dirname "$0")/common.sh"

step "Storing 20 keys"
seq 20 | xargs -P 4 -I{} ./dynamo put "member:$SHOPPER:{}" "value {}" >/dev/null

step "Adding a node"
added=$(./dynamo node add | tee /dev/stderr | grep -oE 'node[0-9]+' | head -1)
listed() { (($(./dynamo status | grep -c "$added=") >= 5)); }
owns_keys() { ./dynamo status | grep -E "^$added +ACTIVE" | grep -qE 'keys +[1-9]'; }
wait_for 10 "every node lists $added" listed
wait_for 60 "$added is active and holds keys" owns_keys

step "Removing $added"
./dynamo node remove "$added"
gone() { ! ./dynamo status | grep -qE "^$added +(ACTIVE|LEAVING|JOINING)"; }
wait_for 60 "$added has left" gone
for i in $(seq 20); do
  [[ $(./dynamo get "member:$SHOPPER:$i") == *"value $i"* ]] || fail "Key $i was lost"
done
pass "$added joined and left, and all 20 keys are still there"
