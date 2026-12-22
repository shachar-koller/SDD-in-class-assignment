#!/usr/bin/env bash
# Scenario 4: both sides of a split cluster accept items, and the carts are merged afterwards.
source "$(dirname "$0")/common.sh"

step "Splitting the cluster"
./dynamo partition node1,node2 node3,node4,node5

step "Adding a different item on each side, as shoppers who can reach only that side"
./dynamo cart add "$SHOPPER" book --only node1
./dynamo cart add "$SHOPPER" lamp --only node4

step "Healing"
./dynamo heal
two_versions() { (($(./dynamo get "$KEY" | grep -o '"items"' | wc -l) == 2)); }
wait_for 40 "one read returns both concurrent carts" two_versions
./dynamo get "$KEY"

step "Reading the cart, which merges them"
./dynamo cart show "$SHOPPER"
has_items Book Lamp || fail "An item was lost"
pass "Both items survived the partition"
