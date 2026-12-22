#!/usr/bin/env bash
# Scenario 3: two of the three home nodes are down, and shopping still works.
source "$(dirname "$0")/common.sh"

./dynamo cart add "$SHOPPER" book
read -r first second _ <<<"$(home_nodes "$KEY")"

step "Killing $first and $second"
kill_nodes "$first" "$second"

step "Adding an item"
./dynamo cart add "$SHOPPER" lamp || fail "The add was refused"

step "Reading the raw value. Too few replicas is allowed, an empty cart is not"
if output=$(./dynamo get "$KEY" 2>&1); then code=0; else code=$?; fi
echo "$output"
[[ $code -ne 3 ]] || fail "The store claimed that the cart does not exist"

step "Starting both nodes"
start_node "$first"; start_node "$second"
wait_for 40 "both items are in the cart" has_items Book Lamp
pass "The add was accepted with two home nodes down, and nothing was lost"
