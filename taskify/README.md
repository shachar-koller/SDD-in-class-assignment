# Dynamo shopping cart

An educational version of Amazon's [Dynamo](https://www.allthingsdistributed.com/files/amazon-dynamo-sosp2007.pdf)
key-value store, with a shopping cart on top. Five equal storage nodes keep accepting items while nodes crash or
the network splits, and the carts are merged afterwards.

## Run it

You need Java 21 or later, Maven and Docker. Node.js is needed only for the web page tests.

```bash
cp .env.example .env        # then change the password and the secret
mvn package
docker compose up -d --build
docker compose --profile spare create node6 node7 node8    # spare nodes, to add later
./dynamo status
```

| Page | Address |
|---|---|
| Demo store, with buttons to cause failures | http://localhost:8090/store.html |
| Operator console and metrics | http://localhost:8090/ |
| Grafana | http://localhost:3000 |

If ports 8081 to 8088 are in use, change `NODE_PORT_PREFIX` in `.env`. `828` gives ports 8281 to 8288.
Stop with `docker compose --profile spare down`. Add `-v` to delete the stored data too.

## Which class does what

All classes are in `src/main/java/dynamo/`.

| Mechanism | What it is for | Class | Paper section |
|---|---|---|---|
| Consistent hashing, virtual nodes, preference list | Decides which nodes store a key | `core/Ring` | 4.2, 4.3 |
| Vector clocks | Tell newer versions from concurrent ones | `core/VectorClock`, `core/Version` | 4.4 |
| Get and put, sloppy quorum | Waits for R or W nodes, using stand-ins for nodes that are down | `node/Coordinator` | 4.5, 4.6 |
| Hinted handoff | Delivers writes a node missed while it was down | `node/HintedHandoff` | 4.6 |
| Merkle trees, anti-entropy | Find and copy differences between replicas | `core/MerkleTree`, `node/AntiEntropy` | 4.7 |
| Gossip | Spreads the list of members and the settings | `node/Membership` | 4.8 |
| Failure detection | Each node's own view of who is up | `node/FailureDetector` | 4.8.3 |
| Adding and removing nodes | Moves keys to their new owners | `node/RangeTransfer` | 4.9 |
| Local storage | Saves writes to disk before confirming them | `node/Storage` | 5 |
| Read repair | Updates old replicas noticed during a read | `node/Coordinator` | 5 |
| Merging carts | Combines concurrent carts without losing items | `cart/CartRepresentation` | 4.4, 6.1 |

A good order for reading: `Ring`, `VectorClock`, `Version`, `Coordinator`, then the rest.

No node is special. The `control` container only kills and starts nodes and serves the web pages; the store works
without it.

## Demo

Open the store, add a product, and log in under "Cause a failure" with the values from `.env`.

| Scenario | In the store page | Script |
|---|---|---|
| Normal cart | Add products; each line says which nodes answered | `scripts/01-normal-cart.sh` |
| A node crashes | Select a home node, Kill, add a product, Restart. A hint appears and is delivered | `scripts/02-node-crash.sh` |
| Two nodes down | The same with two home nodes. Adding still works | `scripts/03-two-nodes-down.sh` |
| Partition | Split. Shop through side A, then side B. Heal, wait a few seconds, choose "any node" and read the cart | `scripts/04-partition.sh` |
| Catching up without hints | Script only | `scripts/05-catch-up.sh` |
| Damaged copy | Select a home node, Damage this cart, read the cart | `scripts/06-corruption.sh` |
| Nodes join and leave | In the console: Add a node, then Remove twice | `scripts/07-membership.sh` |
| Settings and audit | In the console: set R and W to 1. Set them back to 2 afterwards | `scripts/08-settings-audit.sh` |

Each script fails if it does not see the expected result, and restores the cluster at the end.

## Test

```bash
mvn verify                     # unit tests, and clusters of real nodes inside one Java process
node --test web/*.test.js      # cart merge in the web page, using the same cases as the Java test
./dynamo loadtest              # 1,000 requests per second for a minute
./scripts/rolling-kills.sh     # 22,000 requests while nodes are killed one after another
```

### Results

Measured on 22 December 2026 on one laptop, with Docker Desktop limited to 8 CPUs and 8 GB of memory. All five
nodes shared it, along with unrelated containers.

| Target | Load test | Rolling kills |
|---|---|---|
| Reads that succeed, at least 99.99% | 100% of 47,937 | 100% of 10,983 |
| Writes that succeed, at least 99.99% | 100% of 12,063 | 100% of 11,017 |
| 95% of reads under 50 ms | 8.0 ms | 22.1 ms |
| 95% of writes under 100 ms | 17.6 ms | 52.8 ms |
| 99% of requests under 250 ms | reads 18.7 ms, writes 35.3 ms | not a target: about 310 ms |
| 1,000 requests per second for a minute | 1,000 | 400 were sent |

Success is counted after the client's automatic retries, of which the rolling kills test needed 23. The load test
first warms up for 15 seconds, which is not counted: a cluster that has just started cannot take the full load at once.

The first load tests failed badly, with up to 100% errors. Changes made since then:

- Nodes got smaller heaps, because Docker was running out of memory.
- The web server uses ordinary threads instead of virtual ones.
- The load test warms up first.
- A node whose data passed 64 MB rewrote its whole log after almost every write. Fixing this brought the 95th
  percentile for writes from 262 ms to 18 ms.

The first three were changed close together, so their separate effects are not known.

## Differences from the paper

| Here | In the paper | Why |
|---|---|---|
| Each version also records the one event ("dot") that created it | Plain vector clocks | Two devices writing from the same cart through one node would otherwise lose an item |
| A stand-in coordinator signs with a one-off name in the clock | Uses its own name | It may not have seen earlier versions, and its own name would claim that it had |
| A node that may have lost data takes a new name in the clock | Not discussed | The same reason |
| Every replica saves to disk before confirming | Can confirm from memory, with one durable copy | Simpler, and no confirmed write is lost in a crash |
| Regular heartbeats | Normal traffic is enough | The console shows live health |
| Clients retry on another node | Not discussed | Hides a crash from the shopper |
| JSON over HTTP and one log file | Java NIO and storage engines such as Berkeley DB | Easy to read and inspect |

As in the paper, a removed item can reappear after a merge. An added item is never lost.

## Limits

- All keys must fit in memory, and very large values are not a goal.
- When fewer than R replicas answer, a read says so instead of pretending the cart is empty. The store page still
  lets the shopper add items.
- One login is shared by all operators, and local traffic is not encrypted.
- Reading and changing keys needs no login, as in the paper. Do not open the node ports to a public network.
- The control service can control Docker, and through it this whole computer. Keep it on localhost or a private network.

## Moving to a server

This has not been tried yet. The containers listen on localhost only, and
[`tailscale serve`](https://tailscale.com/docs/features/tailscale-serve) can offer those ports to your own Tailscale
network over HTTPS:

1. Start the cluster on the server, and serve each node port and port 8090 on the same port number.
2. Add the address of the page to `DYNAMO_ALLOWED_ORIGINS` in `.env`, then run `docker compose up -d` again.
3. In the console, open "Connection" and enter `https://<server>:808{n}` for the nodes and `https://<server>:8090`.

## Publishing the pages

`.github/workflows/pages.yml` in the repository root can publish `web/` to GitHub Pages. It runs only when started by
hand, because it makes the pages public. The pages hold no passwords, and each viewer connects to a cluster of their
own. Add the address of the published site to `DYNAMO_ALLOWED_ORIGINS` first. Whether browsers let the published page
reach a cluster on localhost has not been tested; the local pages always work.

## Design documents

See `specs/001-dynamo-cart-store/`: `spec.md`, `plan.md`, `research.md` and `contracts/`.
