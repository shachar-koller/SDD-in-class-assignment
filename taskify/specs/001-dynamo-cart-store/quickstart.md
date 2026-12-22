# Quickstart and Validation Guide

Describes how the finished system will be run and checked. Commands are defined in
[contracts/cli.md](./contracts/cli.md) and responses in [contracts/http-api.md](./contracts/http-api.md).

## Prerequisites

- Docker Desktop, running
- JDK 21 or newer, and Maven
- Node.js, only to run the store page's cart merge test

## Start

```bash
cd taskify
cp .env.example .env        # set the operator username, password and cluster secret
mvn verify                  # unit and in-process cluster tests; Docker not needed
node --test web/*.test.js   # store page cart merge
docker compose up -d --build
docker compose --profile spare create node6 node7 node8   # needed to add nodes later
./dynamo status
```

Expected: node1 to node5 are ACTIVE and each sees the others as ALIVE.
Open `http://localhost:8090/` for the console and `http://localhost:8090/store.html` for the store.

## Scenarios

Each has a script in `scripts/` that exits with an error if the expected result is not seen.
The same steps can be done from the store page.

### 1. Normal cart (US1)

```bash
./dynamo cart add alice book --node node1
./dynamo cart add alice lamp --node node2
./dynamo cart add alice mug --node node3
./dynamo cart show alice --node node5
```

Expected: all three items. `./dynamo key cart:alice` shows three home nodes.

### 2. Node crash and hinted handoff (US2)

Kill one of the key's home nodes, add an item, then start the node again.
Expected: the add succeeds, the hint count rises to 1, and it returns to 0 after the restart.

### 3. Two nodes down (US2)

Kill two of the key's home nodes and add an item.
Expected: the add succeeds. A plain `get` may report insufficient replicas, but never an empty cart.

### 4. Partition and merge (US3)

```bash
./dynamo partition node1,node2 node3,node4,node5
./dynamo cart add bob book --only node1
./dynamo cart add bob lamp --only node4
./dynamo heal
./dynamo get cart:bob
./dynamo cart show bob
```

`--only` keeps the client from retrying on the other side, which a real partition would also prevent.

Expected: `get` shows two siblings once healing has spread; `cart show` merges them and has both items.

### 5. Catching up without hints (US4)

Kill a node, write 100 keys, run `./dynamo hints clear <nodeId>`, then start it.
Expected: replicas of all 100 keys agree within 60 seconds.

### 6. Corrupted copy (US7)

Run `./dynamo corrupt cart:alice --node <home node>`, then read the cart.
Expected: the cart is correct, the log reports a bad checksum, and the copy is repaired.

### 7. Membership (US5)

Run `./dynamo node add`, then `./dynamo node remove node6`.
Expected: every node lists node6 within 10 seconds, it receives keys, and no key is lost after removal.

### 8. Settings and audit (US6)

Run `./dynamo config set --r 1 --w 1`, then `./dynamo audit`.
Expected: a weak-consistency warning, the change on every node, and an audit entry. Set both back to 2.

## Performance and availability

```bash
./dynamo loadtest --rps 1000 --seconds 60      # SC-004, SC-005
./scripts/rolling-kills.sh                     # SC-001, SC-003
```

Expected: every target is reported as passed. Record any missed target in the README rather than hiding it.

## Monitoring is optional

Stop the control and monitoring containers and repeat scenario 1. Expected: it still works.

## Hosted console

Open the GitHub Pages copy on the machine running the cluster and allow local network access if asked.
If the browser blocks it, use the local copy.
