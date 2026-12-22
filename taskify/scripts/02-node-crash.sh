#!/usr/bin/env bash
# Scenario 2: a home node crashes, another node keeps a hint for it, and the hint is delivered.
source "$(dirname "$0")/common.sh"

./dynamo cart add "$SHOPPER" book
victim=$(home_nodes "$KEY" | awk '{print $1}')

step "Killing $victim, a home node of this cart"
kill_nodes "$victim"

step "Adding an item while it is down"
./dynamo cart add "$SHOPPER" lamp || fail "The add was refused"
wait_for 15 "a hint is waiting for $victim" hints_waiting "$victim"

step "Starting $victim again"
start_node "$victim"
wait_for 30 "$victim is alive again" seen_alive "$victim"
wait_for 30 "every hint was delivered" no_hints "$victim"
./dynamo key "$KEY" | grep "^$victim:" | grep -q Lamp || fail "$victim did not receive the item"
pass "$victim received the item it missed"
