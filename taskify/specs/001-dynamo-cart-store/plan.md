# Implementation Plan: Dynamo-Style Shopping Cart Store

**Branch**: `001-dynamo-cart-store` | **Date**: 2026-12-22 | **Spec**: [spec.md](./spec.md)

## Summary

A 5-node, leaderless key-value store that follows the Dynamo paper and is demonstrated through a
shopping cart. Every node runs the same small Java program, with one class per Dynamo mechanism.
A separate control service starts and kills containers for the demo. Static web pages provide the
console, the metrics tab and the demo store. Decisions and reasons are in [research.md](./research.md).

**Order of authority**: `MASTER.md`, then the Dynamo paper, then `jack design.md`.

## Technical Context

**Language/Version**: Java 21 (Maven `release` 21; the installed JDK 25 can build it)

**Primary Dependencies**: JDK HTTP server and client, Jackson (JSON), OpenTelemetry SDK. No web framework.

**Storage**: Per-node append-only log with checksums, plus an in-memory index

**Testing**: JUnit 5: unit tests, in-process cluster tests, and scripted scenarios against Docker; Node.js test runner for the store page's cart merge

**Target Platform**: Docker Compose on one machine; current desktop browsers for the pages

**Project Type**: Distributed web service, with a CLI and static web pages

**Performance Goals**: 1,000 requests/s for 1 minute; p95 reads < 50 ms, p95 writes < 100 ms, p99 < 250 ms

**Constraints**: Writes are on disk before being acknowledged; no leader; get/put must work when the
control service, console and monitoring are all down

**Scale/Scope**: 5 nodes by default, up to 8; values up to 4 KB; one cart application

## Constitution Check

*Checked before research and again after design: PASS both times.*

- **I. Faithful to the paper**: PASS. Every listed technique has its own class (see the mapping
  below). Deviations are listed under Paper Deviations.
- **II. Always writeable**: PASS. Sloppy quorum accepts a write while W nodes are reachable. A cart
  add still goes ahead when the preceding read cannot reach R replicas (research R6).
- **III. Educational simplicity**: PASS. One Maven module, three library families, no framework and
  no frontend build. The control service is the one extra program (see Complexity Tracking).
- **IV. Demonstrable under failure**: PASS. Each mechanism has tests, and each required scenario is
  scripted in [quickstart.md](./quickstart.md).
- **V. Design document is the source of truth**: PASS. Stack, defaults and targets come from `MASTER.md`.

## Mechanism Map

| Mechanism | Class | Paper section |
|---|---|---|
| Consistent hashing, virtual nodes, preference list | `core/Ring` | 4.2, 4.3 |
| Versioning and reconciliation | `core/VectorClock`, `core/Version` | 4.4 |
| Get/put coordination and sloppy quorum | `node/Coordinator` | 4.5, 4.6 |
| Hinted handoff | `node/HintedHandoff` | 4.6 |
| Merkle trees and anti-entropy | `core/MerkleTree`, `node/AntiEntropy` | 4.7 |
| Gossip membership | `node/Membership` | 4.8 |
| Failure detection | `node/FailureDetector` | 4.8.3 |
| Adding and removing nodes | `node/RangeTransfer` | 4.9 |
| Local storage | `node/Storage` | 5 |
| Read repair | `node/Coordinator` | 5 |

## Paper Deviations

| Deviation | What the paper does | Why |
|---|---|---|
| Each version also stores the exact event ("dot") that created it, and coordinators replicate their full set of current versions | Plain vector clocks | Two shoppers' devices writing from the same context through the same node would otherwise lose one write, breaking FR-011 (research R4) |
| Substitute coordinators use a one-off name in the clock | Uses the node's own name | They may not have seen earlier versions, so their own name could hide a lost write (research R4) |
| Every replica saves to disk before acknowledging | Optionally buffers writes and asks one replica for a durable write | The spec requires durable acknowledgements; simpler to explain |
| Heartbeats run constantly | Notes that detection driven by normal requests is enough | `MASTER.md` asks for periodic heartbeats, and the console needs live health |
| Clients automatically retry on other nodes | Does not say | Decided during clarification |
| JSON over HTTP, custom log file | Java NIO channels, pluggable engines such as Berkeley DB | Constitution Principle III |

## Project Structure

### Documentation (this feature)

```text
specs/001-dynamo-cart-store/
├── spec.md
├── plan.md
├── research.md
├── data-model.md
├── quickstart.md
├── contracts/
│   ├── http-api.md
│   └── cli.md
└── tasks.md            # created later by /speckit-tasks
```

### Source Code (`taskify/`)

```text
pom.xml
Dockerfile
compose.yml             # node1-node5, spares node6-node8, control, monitoring
README.md
src/main/java/dynamo/
├── core/               # pure logic, no I/O: Ring, VectorClock, Version, MerkleTree
├── http/               # JsonServer: small web server shared by the nodes and the control service
├── node/               # NodeMain, HttpApi, Coordinator, Storage, Membership, FailureDetector,
│                       # HintedHandoff, AntiEntropy, RangeTransfer, FaultInjection, Telemetry
├── client/             # DynamoClient: picks a node, retries, reports outcomes
├── cart/               # CartRepresentation, ItemForSale, CartService (merge by union)
├── control/            # ControlMain: starts, kills and adds containers
└── cli/                # CliMain, LoadTest
src/test/java/dynamo/
├── core/               # unit tests
├── node/               # unit tests for storage, membership, detection
└── cluster/            # 5 real nodes in one JVM, one test class per failure scenario
web/                    # index.html (console and metrics tabs), store.html, cart.js, plain JS and CSS
scripts/                # one script per demo scenario, and rolling-kills.sh
observability/          # collector, Prometheus and Grafana settings
```

**Structure Decision**: One Maven module producing one jar with three entry points (node, control,
CLI). The web pages are plain files, so GitHub Pages can serve them unchanged.

## Build Order

Each step ends with passing tests and something that can be shown.

1. `core/`, `Storage` and cart merge, with unit tests.
2. Get/put with quorum on 5 nodes, Docker Compose and the CLI (US1). Run an early load test.
3. Gossip, heartbeats, sloppy quorum, hinted handoff (US2, US5).
4. Siblings, read repair, anti-entropy (US3, US4).
5. Adding and removing nodes (US5).
6. Control service, login, audit trail, console, metrics (US6).
7. Demo store, failure buttons, scenario scripts, full load test, README (US7). Then publish the pages
   and check that the hosted copy can reach a local cluster.

## Risks

- **Throughput on one laptop** is unproven. The early load test in step 2 shows whether to reduce
  disk flushes or logging before more is built.
- **Hosted page reaching a local cluster** depends on browser permission rules. The locally opened
  page is the fallback (research R11).
- **Docker access gives the control service broad power over the host.** It listens only on the
  local machine, requires login, and accepts only fixed actions on known node names.

## Complexity Tracking

| Addition | Why Needed | Simpler Alternative Rejected Because |
|-----------|------------|-------------------------------------|
| Separate control service | FR-025 needs to restart a process that has been killed | A dead node cannot restart itself, and a simulated "down" flag was ruled out in the spec |
| Prometheus, Grafana and collector containers | Required by `MASTER.md` | The metrics tab alone would not meet the design document |
