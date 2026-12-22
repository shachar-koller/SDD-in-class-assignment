#!/usr/bin/env bash
# Scenario 6: a damaged copy is noticed, ignored and repaired.
source "$(dirname "$0")/common.sh"

./dynamo cart add "$SHOPPER" book
victim=$(home_nodes "$KEY" | awk '{print $1}')

step "Damaging the copy on $victim"
./dynamo corrupt "$KEY" --node "$victim"

step "Reading the cart"
./dynamo cart show "$SHOPPER"
has_items Book || fail "The cart is wrong"
logged() { ./dynamo logs --node "$victim" | grep -i checksum | grep -q "$KEY"; }
repaired() { ./dynamo key "$KEY" | grep "^$victim:" | grep -q Book; }
wait_for 15 "the bad checksum is in the log" logged
wait_for 40 "$victim has a good copy again" repaired
pass "The damage never reached the shopper"
