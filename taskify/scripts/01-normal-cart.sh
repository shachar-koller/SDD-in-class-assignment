#!/usr/bin/env bash
# Scenario 1: a cart is changed through different nodes, and any node can read it.
source "$(dirname "$0")/common.sh"

step "Adding one item through each of three nodes"
./dynamo cart add "$SHOPPER" book --node node1
./dynamo cart add "$SHOPPER" lamp --node node2
./dynamo cart add "$SHOPPER" mug --node node3

step "Reading through a fourth node"
./dynamo cart show "$SHOPPER" --node node5
has_items Book Lamp Mug || fail "An item is missing"
[[ $(home_nodes "$KEY" | wc -w) -eq 3 ]] || fail "Expected three home nodes"
pass "All three items are there, stored on: $(home_nodes "$KEY")"
