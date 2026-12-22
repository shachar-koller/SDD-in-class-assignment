#!/usr/bin/env bash
# Scenario 5: a node catches up by comparing Merkle trees, without any hints.
source "$(dirname "$0")/common.sh"

victim=node3
run=$SHOPPER

step "Killing $victim and writing 100 keys"
kill_nodes "$victim"
seq 100 | xargs -P 4 -I{} ./dynamo put "catchup:$run:{}" "value {}" >/dev/null || fail "A write was refused"

step "Throwing away the hints and starting $victim"
./dynamo hints clear "$victim"
start_node "$victim"
begin=$SECONDS
wait_for 30 "$victim is alive again" seen_alive "$victim"

in_sync() { ! ./dynamo status | grep -qE 'differing ranges [1-9]'; }
all_there() {
  in_sync || return 1
  # Ask each home node directly for its copy; a normal read could hide a missing one.
  ! seq 100 | xargs -P 4 -I{} sh -c '
    out=$(./dynamo key "catchup:'"$run"':{}")
    for n in $(echo "$out" | sed -n "s/^home nodes: //p" | tr -d ,); do
      echo "$out" | grep -q "^$n: .*value {}$" || echo missing
    done' | grep -q missing
}
wait_for 60 "every home node has its copy of all 100 keys" all_there
pass "$victim caught up without hints within $((SECONDS - begin)) s"
