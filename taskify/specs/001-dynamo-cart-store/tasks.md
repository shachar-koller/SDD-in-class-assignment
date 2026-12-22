---

description: "Task list for the Dynamo-style shopping cart store"
---

# Tasks: Dynamo-Style Shopping Cart Store

**Input**: Design documents from `specs/001-dynamo-cart-store/`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md), [data-model.md](./data-model.md), [contracts/](./contracts/)

**Tests**: Included, because FR-027 and FR-028 require them. Write each test first and see it fail.

**Organization**: Grouped by user story, in priority order.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can be done in parallel (different files, no unfinished dependency)
- **[Story]**: the user story the task belongs to
- Paths are relative to `taskify/`. `J/` means `src/main/java/dynamo/` and `T/` means `src/test/java/dynamo/`
- "R4" and similar refer to sections of `research.md`

---

## Phase 1: Setup

- [X] T001 Create `pom.xml` (Java release 21, Jackson, OpenTelemetry SDK and OTLP exporter, JUnit 5, one runnable jar) and the package folders from plan.md under `src/main/java/dynamo/` and `src/test/java/dynamo/`
- [X] T002 [P] Create `.gitignore` (build output, `.env`, node data) and `.env.example` (operator username, password, cluster secret, allowed page origins)
- [X] T003 [P] Create the `dynamo` launcher script that runs `J/cli/CliMain.java` from the built jar

---

## Phase 2: Foundational

**Purpose**: Pure logic, storage and HTTP plumbing that every story needs.

**⚠️ No user story can start until this phase is done.**

### Tests

- [X] T004 [P] Write ring tests in `T/core/RingTest.java`: same result every time, N distinct physical nodes, each of 5 nodes within 30% of its fair share, few keys move when a node is added
- [X] T005 [P] Write versioning tests in `T/core/VersionTest.java`: newer replaces older, concurrent versions both kept, two writes from the same context through one node both kept (R4), truncation gives an extra sibling and never a loss
- [X] T006 [P] Write storage tests in `T/node/StorageTest.java`: data survives reopening, incomplete last line dropped, bad checksum treated as missing, compaction keeps data, repeated request ID not applied twice, counters never repeat after a restart

### Implementation

- [X] T007 [P] Implement `J/core/Ring.java` with MD5 positions and preference lists (R2), using `data-model.md` `Member.virtualNodes`
- [X] T008 [P] Implement `J/core/VectorClock.java` with merge, compare and truncation (R4), following `data-model.md` `VectorClock.entries` and `VectorClock.actor`
- [X] T009 Implement `J/core/Version.java` with the obsolete rule and duplicate-request collapse (R4, R5), following `data-model.md` `Version.value`, `Version.context`, `Version.dot`, `Version.requestId`, `Version.timestamp` and `Version.checksum` (depends on T008)
- [X] T010 Implement `J/node/Storage.java`: checksummed log, shared disk flush, in-memory index, compaction, per-key locking, storage ID and node-wide counter (R4, R7), following `data-model.md` `KeyRecord.key`, `KeyRecord.versions` and `KeyRecord.recentRequestIds` (depends on T009)
- [X] T011 [P] Implement `J/node/ClusterConfig.java` with defaults and validation from `data-model.md` `ClusterConfig.n`, `ClusterConfig.r`, `ClusterConfig.w`, `ClusterConfig.gossipIntervalMs`, `ClusterConfig.heartbeatIntervalMs`, `ClusterConfig.suspectAfterMisses`, `ClusterConfig.unreachableAfterMs`, `ClusterConfig.slowReplyMs`, `ClusterConfig.recoverAfterReplies`, `ClusterConfig.replicaTimeoutMs`, `ClusterConfig.requestTimeoutMs`, `ClusterConfig.antiEntropyIntervalMs`, `ClusterConfig.clockLimit` and `ClusterConfig.version`
- [X] T012 [P] Implement `J/node/AuditLog.java`, an append-only file following `data-model.md` `AuditEntry.time`, `AuditEntry.user`, `AuditEntry.action`, `AuditEntry.parameters`, `AuditEntry.result` and `AuditEntry.recordedBy`
- [X] T013 [P] Implement `J/node/EventLog.java`: recent events in memory plus standard output, each with node ID and request ID
- [X] T014 Implement `J/node/HttpApi.java`: routing, JSON errors, allowed origins, operator login for `/admin/*`, cluster secret for `/internal/*`, and `GET /health`, per `contracts/http-api.md` (depends on T012, T013)
- [X] T015 Implement `J/node/PeerClient.java`: calls to `/internal/*` with timeouts, sender node ID and cluster secret (depends on T014)

**Checkpoint**: T004 to T006 pass.

---

## Phase 3: User Story 1 - Shopper adds to cart and reads it back (P1) 🎯 MVP

**Goal**: A replicated cart that can be written and read through any node.

**Independent Test**: On 5 nodes, add three items through different nodes and read all three from another node.

### Tests

- [X] T016 [P] [US1] Create the test harness `T/cluster/TestCluster.java`: starts, abruptly stops and restarts real nodes on random ports, with short intervals
- [X] T017 [P] [US1] Write cart tests in `T/cart/CartServiceTest.java`: union, larger quantity kept, same result in either order, last item removed. Put the merge examples in `src/test/resources/cart-merge-cases.json` so T072 can reuse them
- [X] T018 [US1] Write client API contract tests in `T/cluster/KvApiTest.java`: get, put, not found, invalid request, context returned, missing login refused on `/admin/*` (depends on T016)
- [X] T019 [US1] Write quorum tests in `T/cluster/QuorumTest.java`: any node accepts requests, data reaches N home nodes, success after W, duplicate request ID applied once (depends on T016)

### Implementation

- [X] T020 [US1] Implement `J/node/Coordinator.java`: forwarding, save locally first, parallel replication, replies after R or W, combined context, and the success, failure and unknown results (R3, R4)
- [X] T021 [US1] Add `/kv/{key}`, `/internal/forward`, `/internal/read` and `/internal/write` to `J/node/HttpApi.java` per `contracts/http-api.md`, checking `data-model.md` `KeyRecord.key` and `Version.value` (depends on T020)
- [X] T022 [US1] Implement `J/node/NodeMain.java`: settings from the environment, a fixed starting member list, clean startup and shutdown (depends on T021)
- [X] T023 [P] [US1] Implement `J/client/DynamoClient.java`: node choice, retries on other nodes with the same request ID, and an overall limit from `DYNAMO_TIMEOUT_MS`
- [X] T024 [P] [US1] Implement `J/cart/ItemForSale.java` following `data-model.md` `ItemForSale.id`, `ItemForSale.name`, `ItemForSale.priceCents` and `ItemForSale.quantity`
- [X] T025 [US1] Implement `J/cart/CartRepresentation.java` following `data-model.md` `CartRepresentation.items`, its merge rule, and the JSON format in its "Cart application" section (depends on T024)
- [X] T026 [US1] Implement `J/cart/CartService.java`: read, merge, change, write back, using the `cart:<shopper>` key format from `data-model.md` (depends on T023, T025)
- [X] T027 [US1] Implement `J/cli/CliMain.java` with the data and cart commands and exit codes from `contracts/cli.md` (depends on T026)
- [X] T028 [P] [US1] Create `Dockerfile` and `compose.yml` with node1 to node5, a data volume for each, and spares node6 to node8 in the `spare` profile (R12)
- [X] T029 [US1] Implement `J/cli/LoadTest.java` per `contracts/cli.md`, run it against Docker, and record first results in `README.md` (depends on T027, T028)
- [X] T030 [US1] Create `scripts/01-normal-cart.sh` for quickstart scenario 1 and run it (depends on T027, T028)

**Checkpoint**: The MVP works on Docker, and the throughput risk has been measured.

---

## Phase 4: User Story 2 - Cart writes keep succeeding while nodes fail (P1)

**Goal**: Adds keep working with one or two nodes down, and missed writes are delivered later.

**Independent Test**: Kill a home node, add an item, see one hint, restart the node, see the hint count return to 0.

### Tests

- [X] T031 [P] [US2] Write detector tests in `T/node/FailureDetectorTest.java`: every state change, including slow replies
- [X] T032 [P] [US2] Write hinted handoff tests in `T/cluster/HintedHandoffTest.java`: hint created, survives a substitute restart, retried with growing delays, deleted only after confirmation
- [X] T033 [P] [US2] Write node failure tests in `T/cluster/NodeFailureTest.java`: each node killed in turn, two killed at once, coordinator killed mid-request, fewer than W nodes, and no false "not found" (R6)

### Implementation

- [X] T034 [US2] Implement `J/node/FailureDetector.java` with constant heartbeats and `/internal/heartbeat` (R8), following `data-model.md` `PeerHealth.state`, `PeerHealth.lastContact`, `PeerHealth.missedInARow` and `PeerHealth.lastLatencyMs`
- [X] T035 [US2] Extend `J/node/Coordinator.java` with sloppy quorum, substitutes, one-off clock names and the R6 read rule (depends on T034)
- [X] T036 [US2] Implement `J/node/HintedHandoff.java` with durable hints and retries (R10), following `data-model.md` `Hint.targetNode`, `Hint.key`, `Hint.versions`, `Hint.attempts` and `Hint.nextAttemptAt` (depends on T035)
- [X] T037 [US2] Extend `J/cart/CartService.java` so an add continues with a partial read (R6) (depends on T035)
- [X] T038 [US2] Add `GET /admin/status`, `GET /admin/keys/{key}` and `DELETE /admin/hints/{nodeId}` to `J/node/HttpApi.java`, with an audit entry for clearing hints, and `status`, `key` and `hints clear` to `J/cli/CliMain.java` (depends on T036)
- [X] T039 [US2] Create `scripts/02-node-crash.sh` and `scripts/03-two-nodes-down.sh` for quickstart scenarios 2 and 3 and run them (depends on T037, T038)

**Checkpoint**: The "always writeable" goal can be shown live.

---

## Phase 5: User Story 3 - Conflicting versions are detected and merged (P2)

**Goal**: Both sides of a split accept writes, and nothing added is lost after healing.

**Independent Test**: Split the cluster, add a different item on each side, heal, see two siblings, merge to one cart with both items.

### Tests

- [X] T040 [P] [US3] Write partition tests in `T/cluster/PartitionTest.java`: writes on both sides, siblings after healing, merge replaces both, automatic replacement of an older version
- [X] T041 [P] [US3] Write a same-node conflict test in `T/cluster/ConcurrentWriteTest.java`: many clients add to one cart at once and no item is lost

### Implementation

- [X] T042 [US3] Implement partitioning in `J/node/FaultInjection.java`, refusing internal traffic in both directions, following `data-model.md` `FaultState.blockedPeers`
- [X] T043 [US3] Add `PUT /admin/faults/partition` with an audit entry to `J/node/HttpApi.java`, and apply blocking in `J/node/PeerClient.java` (depends on T042)
- [X] T044 [US3] Make `J/cart/CartService.java` write merged carts back and report that a merge happened, and show it in `J/cli/CliMain.java`

**Checkpoint**: Vector-clock and cart-merge reconciliation both pass their tests.

---

## Phase 6: User Story 4 - Replicas converge after recovery (P2)

**Goal**: Replicas that missed updates catch up without help.

**Independent Test**: Stop a node, write 100 keys, delete its hints, restart it, and see all replicas agree within 60 seconds.

### Tests

- [X] T045 [P] [US4] Write tree tests in `T/core/MerkleTreeTest.java`: equal data gives equal hashes in any insertion order, one change is found in the right bucket
- [X] T046 [P] [US4] Write convergence tests in `T/cluster/ConvergenceTest.java`: read repair, 100 missed keys without hints, empty disk, siblings preserved, corrupted copy ignored and repaired

### Implementation

- [X] T047 [P] [US4] Implement `J/core/MerkleTree.java` with 16 buckets per key range (R10)
- [X] T048 [US4] Add read repair to `J/node/Coordinator.java`, running after the reply is sent (R10)
- [X] T049 [US4] Implement `J/node/AntiEntropy.java` with `/internal/merkle` and `/internal/transfer`, sending only keys that differ (R10), and reporting the number of differing ranges in `GET /admin/status` (R13) (depends on T047)
- [X] T050 [US4] Add corruption to `J/node/FaultInjection.java` and `POST /admin/faults/corrupt` with an audit entry to `J/node/HttpApi.java` (R12)
- [X] T051 [US4] Create `scripts/05-catch-up.sh` for quickstart scenario 5 and run it (depends on T049)

**Checkpoint**: The cluster repairs itself after any scenario so far.

---

## Phase 7: User Story 5 - Discovery and failure detection without a leader (P2)

**Goal**: Joins, removals and settings spread by gossip, and key ranges move safely.

**Independent Test**: Start 4 nodes, add a fifth, and see every node list it and keys move. Kill and restart a node and see its health change on all others.

### Tests

- [X] T052 [P] [US5] Write membership tests in `T/node/MembershipTest.java`: newer entry wins, stale entry ignored, allowed status changes, removed node returns only with a higher incarnation
- [X] T053 [P] [US5] Write join and leave tests in `T/cluster/MembershipChangeTest.java`: known everywhere within 10 seconds, no key lost during writes, dead node removed, second change refused, removal below N refused, hints for a removed node re-routed
- [X] T054 [P] [US5] Write leaderless tests in `T/cluster/LeaderlessTest.java`: each node killed in turn while the rest work, and marked UNREACHABLE by all others within 10 seconds

### Implementation

- [X] T055 [US5] Implement `J/node/Membership.java` with seeds, gossip, saved state and `/internal/gossip`, also carrying `ClusterConfig` and health views (R8), following `data-model.md` `Member.nodeId`, `Member.address`, `Member.virtualNodes`, `Member.status`, `Member.incarnation` and `Member.version`
- [X] T056 [US5] Replace the fixed member list with `Membership` in `J/node/NodeMain.java` and rebuild the ring on each change (depends on T055)
- [X] T057 [US5] Implement `J/node/RangeTransfer.java` for joins and removals, deleting old copies only after confirmation (R9) (depends on T056)
- [X] T058 [US5] Send new writes to joining nodes in `J/node/Coordinator.java` without counting them towards W, and re-route hints for removed nodes in `J/node/HintedHandoff.java` (depends on T057)
- [X] T059 [US5] Add `POST /admin/members`, `DELETE /admin/members/{nodeId}` and `GET /admin/ring` with audit entries to `J/node/HttpApi.java`, and `ring` and `node remove` to `J/cli/CliMain.java` (depends on T058)

**Checkpoint**: All storage mechanisms from the paper are complete.

---

## Phase 8: User Story 6 - Operator monitors and controls the cluster (P3)

**Goal**: A logged-in operator can see and change the cluster from the console, CLI or API.

**Independent Test**: Log in, view the ring, change W from 2 to 1, and see it on every node and in the audit trail.

### Tests

- [X] T060 [P] [US6] Write settings tests in `T/cluster/ConfigChangeTest.java`: change reaches every node, weak setting warns, N above cluster size refused, wrong login refused, audit entry written
- [X] T061 [P] [US6] Write control service tests in `T/control/ControlMainTest.java` using a fake Docker command: login required, unknown node names refused, partly applied partition reported

### Implementation

- [X] T062 [US6] Add `PUT /admin/config`, `GET /admin/logs` and `GET /admin/audit` to `J/node/HttpApi.java`, setting `data-model.md` `ClusterConfig.updatedBy` from the login and writing an audit entry for each change
- [X] T063 [US6] Implement `J/node/Telemetry.java` for request, latency, hint, sibling, repair, retry and convergence metrics, and add `POST /client-outcomes` to `J/node/HttpApi.java` (R13) (depends on T062)
- [X] T064 [P] [US6] Create `observability/` settings for the collector, Prometheus and Grafana (one dashboard) and add the containers to `compose.yml`
- [X] T065 [US6] Implement `J/control/ControlMain.java` per `contracts/http-api.md`: kill, start, add, partition, heal, metrics, audit, and serving `web/`; add it to `compose.yml` bound to the local machine only (R12, R13). Warn when a split leaves a group with fewer than W nodes (depends on T064)
- [X] T066 [US6] Send final outcomes and attempt counts from `J/client/DynamoClient.java` in the background (depends on T063)
- [X] T067 [US6] Add the remaining operator commands from `contracts/cli.md` to `J/cli/CliMain.java` (depends on T062, T065)
- [X] T068 [US6] Create `web/api.js`: configurable addresses, login, retries with the same request ID, outcome reports (depends on T063)
- [X] T069 [US6] Create the cluster tab in `web/index.html`, `web/console.js` and `web/style.css`: ring, health, keys, hints, membership views, partitions, settings, logs and audit trail, plus forms to get and put a key and to add and remove nodes (depends on T065, T068)
- [X] T070 [US6] Create the metrics tab in `web/index.html` and `web/metrics.js`: throughput, latency percentiles, availability, hint backlog, siblings, retries, convergence, and a Grafana link (depends on T065, T069)
- [X] T071 [US6] Create `scripts/07-membership.sh` and `scripts/08-settings-audit.sh` for quickstart scenarios 7 and 8 and run them (depends on T067)

**Checkpoint**: Console, CLI and API give the same results.

---

## Phase 9: User Story 7 - Demonstrate failures from a demo store (P3)

**Goal**: A presenter runs every failure scenario from one page.

**Independent Test**: Run each scenario from the store page, without a terminal, in under 2 minutes each.

- [X] T072 [US7] Create the product list and cart in `web/store.html` and `web/store.js`, with the key format, cart JSON and merge rule from `data-model.md` in `web/cart.js`. First write `web/cart.test.js`, which runs the shared cases from T017. Show which nodes served each request, hinted writes and merges
- [X] T073 [US7] Add failure controls to `web/store.html` and `web/failures.js`: kill one or several, restart, split, heal, corrupt, and choose which side of a split to shop from. Default to a 2-and-3 split and show the warning for others (depends on T072)
- [X] T074 [US7] Create `scripts/04-partition.sh` and `scripts/06-corruption.sh` for quickstart scenarios 4 and 6 and run them
- [X] T075 [US7] Rehearse every scenario from `web/store.html` in a browser, time each one, and write the demo steps in `README.md` (depends on T073)

**Checkpoint**: The demo is ready.

---

## Phase 10: Polish

- [X] T076 [P] Create `scripts/rolling-kills.sh`: at least 10,000 reads and 10,000 writes while nodes are killed and restarted one at a time (SC-001, SC-003)
- [X] T077 Run `scripts/rolling-kills.sh` and the full `./dynamo loadtest`, fix problems in the code they point to, and record results and any missed targets in `README.md` (depends on T076)
- [X] T078 [P] Add a short comment with the paper section to each class listed in plan.md's Mechanism Map under `src/main/java/dynamo/`
- [ ] T079 Finish `README.md`: how to run and test, the mechanism-to-class-to-paper table, paper deviations, known limits, and moving to a server with Tailscale. Ask a classmate to match each mechanism to its class using only the README, and time it (SC-010: under 10 minutes)
- [ ] T080 Publish `web/` through `../.github/workflows/pages.yml` (GitHub reads workflows only from the repository root), only after the team agrees to make it public, and check that the hosted page can reach a local cluster (R11)
- [X] T081 Run all of `quickstart.md` from a fresh clone, including with control and monitoring stopped, and correct any step that is wrong

---

## Dependencies & Execution Order

```text
Setup -> Foundational -> US1 -> US2 -> US3 -> US4 -> US5 -> US6 -> US7 -> Polish
```

- **US2** needs US1.
- **US3** needs US2. After a split heals, the two histories meet through hint delivery.
- **US4** needs US2, and can be built alongside US3 if edits to `HttpApi.java` and `FaultInjection.java` are coordinated.
- **US5** needs US2 for health and hints, and US4 for `/internal/transfer` and rebuilding after a dead node is removed.
- **US6** needs US3 and US5, because it exposes partitions and membership.
- **US7** needs US4 and US6.

Within a story: tests, then logic, then endpoints and commands, then the scenario script.

## Parallel Examples

- **Foundational**: T004, T005, T006 together; then T007, T008, T011, T012, T013
- **US1**: T016, T017 together, then T018; later T023, T024, T028 alongside T020
- **US2**: T031, T032, T033 together
- **US3**: T040, T041 together
- **US4**: T045, T046 together; then T047 alongside T048
- **US5**: T052, T053, T054 together
- **US6**: T060, T061 together; then T064 alongside T062
- **US7**: T074 alongside T072
- **Polish**: T076 and T078 together

## Implementation Strategy

1. **MVP**: Phases 1 to 3 (T001 to T030). Stop, run scenario 1, and look at the load test result.
2. **Core claim**: Add US2. The project can now demonstrate "always writeable".
3. **Complete Dynamo**: Add US3, US4 and US5. Every mechanism in the constitution is now present.
4. **Presentation**: Add US6 and US7, then Polish.

Commit after each task or small group so graders can see the process.
