#!/usr/bin/env bash
# Availability while nodes are killed and restarted one at a time (SC-001, SC-003).
source "$(dirname "$0")/common.sh"

# 400 requests/s for 55 s, half of them reads: about 11,000 reads and 11,000 writes.
./dynamo loadtest --rps 400 --seconds 55 --reads 50 --value-bytes 1024 --availability-only &
load=$!
sleep 18   # Preparation and warm-up.
node=1
while kill -0 "$load" 2>/dev/null; do
  kill_nodes "node$node" >/dev/null; echo "killed node$node"
  sleep 4
  start_node "node$node" >/dev/null; echo "started node$node"
  wait_for 25 "node$node is back" seen_alive "node$node"
  node=$((node % 5 + 1))
done
wait "$load"
