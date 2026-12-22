# Feature Specification: Dynamo-Style Shopping Cart Store

**Feature Branch**: `001-dynamo-cart-store`

**Created**: 2026-12-15

**Status**: Draft

**Input**: User description: "Amazon Dynamo implementation: a decentralized, highly available,
always-writeable key-value store built around a shopping-cart example, with consistent-hashing
ring, replication, quorums, vector clocks, gossip membership, failure detection, hinted handoff,
anti-entropy, a monitoring/control console, a CLI, an API, and a fake store page to demonstrate
failure scenarios." (full team design notes supplied with the `/speckit-specify` command)

## Clarifications

### Session 2026-12-22

- Q: When `MASTER.md` and `jack design.md` disagree, which one should the project follow? → A: `MASTER.md` is the source of truth; `jack design.md` only supplies details `MASTER.md` leaves out, and its extra features stay out of scope.
- Q: If a shopper removes an item while the cluster is split or a node is out of date, may that item reappear when the conflicting carts are merged? → A: Yes, as in the Dynamo paper; as a general rule, follow the Dynamo paper.
- Q: When you present the project, where will the 5-node cluster that the GitHub Pages console connects to be running? → A: Locally for now; it may later run on the team's own server, reached by others over Tailscale.
- Q: Should a request that fails at first but succeeds on an automatic client retry through another node, within the time limit, count as a success? → A: Yes; only the final result counts, and retries are shown separately in the metrics.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Shopper adds to cart and reads it back (Priority: P1)

A shopper (through the demo store page, the CLI, or the API) adds an item to their cart. The
client first reads the latest cart for the shopper's key, adds the item to the cart's item list,
and writes the whole new cart back together with the version context it read. Any node in the
cluster can receive the request; the receiving node routes it to the nodes responsible for that
key. Reading the cart later returns the item.

**Why this priority**: This is the core value of Dynamo: a replicated key-value store that
accepts cart writes and returns them. Every other story builds on it.

**Independent Test**: Start a 5-node cluster, add three items to one cart via different nodes,
read the cart from yet another node, and confirm all three items are present.

**Acceptance Scenarios**:

1. **Given** a healthy 5-node cluster with N=3, R=2, W=2, **When** a client writes a cart to any
   node, **Then** the write is acknowledged once at least W replicas have stored it, and the cart
   is stored on the N replicas responsible for that key.
2. **Given** a stored cart, **When** a client reads it from any node, **Then** it receives the
   cart contents plus an opaque version context to send back with its next write.
3. **Given** a key that has never been written, **When** a client reads it, **Then** it receives
   an explicit "not found" result (an empty cart for the store page), not an error.

---

### User Story 2 - Cart writes keep succeeding while nodes fail (Priority: P1)

While one or more nodes are crashed or unreachable, shoppers can still add items to their carts.
If a node that should hold a replica is down, the write goes to the next healthy node on the
ring, which stores it together with a "hint" naming the intended owner. When the owner comes back,
the hinted copy is delivered to it and the substitute drops its copy.

**Why this priority**: "Always writeable" is the main goal of the project and of Dynamo.

**Independent Test**: Kill one replica node for a key, write to the cart, confirm success and that
a hint is visible on a substitute node; restart the killed node and confirm the hint is delivered
and the hint count returns to zero.

**Acceptance Scenarios**:

1. **Given** one of a key's N replicas is down, **When** a client writes that key, **Then** the
   write succeeds and a substitute node holds a hinted copy for the down node.
2. **Given** a substitute holds hinted copies, **When** the intended node becomes reachable,
   **Then** the hints are delivered (retrying with increasing delays until it succeeds) and
   removed from the substitute.
3. **Given** two of five nodes are down, **When** clients write any key, **Then** writes still
   succeed with W=2.
4. **Given** any single node is down, **When** clients read any key, **Then** reads still succeed
   with R=2.

---

### User Story 3 - Conflicting cart versions are detected and merged (Priority: P2)

When the cluster is split into two partitions and the same cart is updated on both sides, both
versions are kept. Versions are tracked by vector clocks, so the system can tell whether one
version is newer (it replaces the older one automatically — "syntactic" reconciliation) or the two
are concurrent (both are returned to the client as siblings). The client merges concurrent carts
by taking the union of their items ("semantic" reconciliation) and writes the merged cart back,
which replaces both siblings.

**Why this priority**: Versioning and reconciliation are what make an always-writeable store
correct, and are a key part of the paper.

**Independent Test**: Partition the cluster into two groups, add a different item to the same cart
on each side, heal the partition, read the cart, and confirm two siblings are returned; write the
merged cart and confirm a single version containing both items remains.

**Acceptance Scenarios**:

1. **Given** version B was written using the context of version A, **When** both reach a replica,
   **Then** only B is kept.
2. **Given** two versions written concurrently on different partitions, **When** a client reads
   the key, **Then** both versions are returned along with a combined context.
3. **Given** a client receives siblings, **When** it writes a merged cart with the combined
   context, **Then** subsequent reads return only the merged cart.
4. **Given** the demo store page receives siblings, **When** it displays the cart, **Then** it
   merges them automatically (item union) and shows the shopper that a merge happened.

---

### User Story 4 - Replicas converge after recovery (Priority: P2)

After a node recovers from a crash or a partition heals, replicas that missed updates catch up
without operator action: stale replicas seen during a read are updated on the spot (read repair),
and nodes periodically compare their data with the other replicas of the same key ranges and copy
over whatever is missing (anti-entropy, comparing hash summaries of key ranges so only differing
ranges are transferred).

**Why this priority**: Eventual consistency only holds if divergent replicas actually converge.

**Independent Test**: Stop a node, write 100 keys it should hold, wipe its hints from the
substitutes, restart it, wait, and confirm the restarted node holds the latest version of all 100 keys.

**Acceptance Scenarios**:

1. **Given** a read sees a replica with an older version, **When** the read completes, **Then**
   that replica is updated with the newest version.
2. **Given** a recovered node missing data and no hints available, **When** anti-entropy runs,
   **Then** the node receives all missing or newer versions for the key ranges it holds.
3. **Given** all nodes are healthy and no new writes occur, **When** recovery completes, **Then**
   all replicas of every key hold identical versions within 60 seconds.

---

### User Story 5 - Nodes discover each other and detect failures without a leader (Priority: P2)

Each node keeps its own membership table (which nodes exist, their ring positions, and their
health). At a configurable interval each node picks another node at random and exchanges
membership information (gossip), so joins, leaves, and health changes spread across the cluster.
Each node also independently checks the other nodes with periodic heartbeats and classifies each
as ALIVE, SUSPECT, UNREACHABLE, or RECOVERING based on whether and how quickly it responds.

**Why this priority**: Decentralized membership removes the single point of failure and drives
routing, hinted handoff, and recovery.

**Independent Test**: Start 4 nodes, add a fifth, and confirm all nodes list it within a bounded
time and keys are redistributed; kill a node and confirm every other node marks it SUSPECT then
UNREACHABLE; restart it and confirm it goes RECOVERING then ALIVE.

**Acceptance Scenarios**:

1. **Given** a running cluster, **When** an operator adds a node, **Then** every node learns of it
   via gossip and the new node takes over its share of key ranges (receiving the data for them).
2. **Given** an operator removes a node, **When** membership has converged, **Then** its key
   ranges are taken over by the remaining nodes and no data is lost.
3. **Given** a node stops responding, **When** heartbeats time out, **Then** other nodes move it
   from ALIVE to SUSPECT to UNREACHABLE, and route around it.
4. **Given** there is no designated leader, **When** any single node is killed, **Then** the rest
   of the cluster keeps operating normally.

---

### User Story 6 - Operator monitors and controls the cluster (Priority: P3)

A logged-in operator uses a browser console to see the hash ring (nodes and their virtual
positions), per-node health, stored-key counts, pending hint counts, membership views, current
partitions, logs, and an audit trail of operator actions. A second tab shows metrics: request
rates, latencies, availability, hint backlog, and convergence. The operator can change N, R, and
W and gossip/heartbeat intervals from the console, the CLI, or the API. A warning appears when
R + W ≤ N, but the setting is allowed.

**Why this priority**: Needed to demonstrate and explain the system, but the store works without
it.

**Independent Test**: Log in, view the ring for a 5-node cluster, change W from 2 to 1, and
confirm the change is applied cluster-wide, logged in the audit trail, and reflected in behavior.

**Acceptance Scenarios**:

1. **Given** valid credentials, **When** the operator logs in, **Then** the console shows the
   ring and health of all nodes; invalid credentials are rejected.
2. **Given** the console is open, **When** a node goes down, **Then** its health indicator
   changes within a few seconds without a page reload.
3. **Given** the operator sets R=1, W=1, N=3, **When** they save, **Then** a weak-consistency
   warning is shown, the setting is applied, and an audit entry records who changed what and when.
4. **Given** the same configuration change, **When** made via the CLI or API instead, **Then**
   the result is identical.

---

### User Story 7 - Demonstrate failure scenarios from a demo store (Priority: P3)

A presenter uses a simple fake online store page (product list + cart) alongside failure
controls: kill/restart a node, kill several nodes, split the cluster into two partitions and heal
it, and corrupt a stored value on one node. The page shows which nodes served each request, when
hints or siblings occur, and how the cart recovers.

**Why this priority**: The grade depends on visibly demonstrating Dynamo's behavior under failure.

**Independent Test**: Run each scripted scenario from the store page and confirm the observed
behavior matches the expected outcome described for that scenario.

**Acceptance Scenarios**:

1. **Given** the store page, **When** the presenter kills a node and adds an item, **Then** the
   add succeeds and the page shows a hinted write.
2. **Given** a partition is created, **When** the cart is changed on both sides and the partition
   is healed, **Then** the page shows siblings being detected and merged.
3. **Given** a value is corrupted on one replica, **When** the key is read, **Then** the corrupted
   copy is detected, ignored, and repaired from a healthy replica.

---

### Edge Cases

- **More than N−W nodes down for a key**: sloppy quorum uses the next healthy nodes on the ring,
  so writes still succeed as long as at least W nodes in the whole cluster are reachable; only if
  fewer than W nodes are reachable does the write fail with a clear "insufficient replicas" error.
- **Fewer than R replicas reachable on read**: the read returns an error stating how many replicas
  responded; it never returns a fabricated empty cart.
- **Coordinator dies mid-request**: the client automatically retries on another node; a retried
  write with the same request ID is not applied twice, within the limit in FR-005.
- **Write times out before W acknowledgements**: some replicas may already have stored it, so the
  client is told the outcome is unknown (distinct from a confirmed failure) and may safely retry
  with the same request ID.
- **Deleted items reappearing**: because concurrent carts are merged by union, an item removed on
  one side of a partition can reappear after merge. This is the behavior described in the Dynamo
  paper; it is accepted and documented, and the shopper can remove the item again.
- **Vector clock growth**: clocks are truncated once they exceed a configurable number of entries
  (default 10), dropping the oldest entry, as in the paper.
- **Both sides of a partition accept writes**: expected; both histories are preserved as siblings.
- **Node restarts with its storage intact**: it keeps its data and catches up only on what it
  missed.
- **Node restarts with its storage lost**: it is filled back in by hinted handoff and anti-entropy.
- **N larger than the number of nodes**: the configuration is rejected with an explanation.
- **Hint target removed permanently**: hints for a node that left the cluster are re-routed to the
  key's current owners instead of being retried forever.
- **Clock skew between nodes**: timestamps never decide which version wins. They are used for display,
  metrics, and choosing the oldest vector clock entry to drop.

## Requirements *(mandatory)*

### Functional Requirements

**Data and client interface**

- **FR-001**: The system MUST store opaque values addressed by a string key and offer exactly two
  data operations: get(key) and put(key, context, value).
- **FR-002**: get MUST return all current (non-superseded) versions of the value plus a version
  context; put MUST accept the context from a prior get so the new version is recorded as its
  descendant.
- **FR-003**: The shopping-cart client model MUST represent a cart as a list of items for sale
  (item id, name, price, quantity); each add or remove is done by reading the cart, modifying the
  list client-side, and writing the full cart back.
- **FR-004**: The cart client MUST merge concurrent cart versions by union of items (taking the
  larger quantity for an item present in both) and write the merged result back. An added item MUST
  never be lost in a merge; a removed item MAY reappear, and no removal markers are kept.
- **FR-005**: Every request MUST carry a unique request ID that is recorded with the stored version
  and in logs, so duplicate retries are not applied twice and requests can be traced. Replicas
  remember at least the last 20 request IDs per key; an older duplicate may appear as a sibling,
  which the cart merge handles without losing items. The store page and CLI MUST automatically retry a failed or timed-out request through other nodes, with the same request
  ID, until it succeeds or the request deadline passes.

**Partitioning and routing**

- **FR-006**: Keys MUST be placed on a consistent-hashing ring; each physical node MUST own a
  configurable number of virtual positions (default 128).
- **FR-007**: The preference list for a key MUST be the first N distinct physical nodes found
  walking clockwise from the key's position.
- **FR-008**: Any node MUST accept any client request; if it is not in the key's preference list it
  MUST forward the request to a node that is, which acts as coordinator. If none of those nodes is
  reachable, a healthy substitute coordinates instead.

**Replication, quorum, and versioning**

- **FR-009**: The coordinator MUST send writes to the N preference-list nodes and report success
  after W acknowledgements; reads MUST wait for R responses. A replica MUST acknowledge a write
  only after storing it durably, and every request MUST have a configurable deadline.
- **FR-010**: N, R, and W MUST be configurable at runtime (defaults 3/2/2); settings with R + W ≤ N
  MUST be allowed but flagged with a warning; N greater than the cluster size MUST be rejected.
- **FR-011**: Each stored version MUST carry a vector clock; a version MUST be discarded once
  another version's history includes it, and concurrent versions MUST all be kept, including two
  writes made from the same context through the same node.
- **FR-012**: Each stored version MUST also record a wall-clock timestamp and request ID. Neither
  may decide which version wins. Request IDs are also used to ignore duplicate retries (FR-005), and
  timestamps of vector clock entries only to choose which entry to drop when a clock is too long.

**Failure handling and recovery**

- **FR-013**: When a preference-list node is unreachable, the coordinator MUST write to the next
  healthy node on the ring with a hint naming the intended node (sloppy quorum).
- **FR-014**: Nodes holding hints MUST retry delivery to the intended node with exponential backoff
  and delete the hint after successful delivery; hints MUST survive a restart of the node holding
  them.
- **FR-015**: After a read, the coordinator MUST update any responding replica that returned a
  stale version (read repair).
- **FR-016**: Nodes MUST periodically run anti-entropy with the other replicas of their key ranges,
  comparing hash trees of the ranges and exchanging only the keys that differ.
- **FR-017**: Each node MUST keep its data in local durable storage that survives a process
  restart, and MUST detect corrupted stored values (e.g. via a checksum) and treat them as missing
  so they get repaired from other replicas.

**Membership and failure detection**

- **FR-018**: Each node MUST maintain a membership table and gossip it with a randomly chosen peer
  at a configurable interval; there MUST be no permanent leader or central coordinator.
- **FR-019**: Operators MUST be able to explicitly add and remove nodes; on change, key ranges
  MUST be handed over to the new owners.
- **FR-020**: Each node MUST independently probe peers with periodic heartbeats (configurable
  interval) and classify each peer as ALIVE, SUSPECT (slow replies or several consecutive missed
  heartbeats), UNREACHABLE (no successful communication for a longer configurable period), or
  RECOVERING (responding again after being unreachable, before being promoted back to ALIVE).

**Operator interfaces and demo**

- **FR-021**: The system MUST offer three equivalent control surfaces — a browser console, a CLI,
  and an API — for data operations, configuration changes, and cluster inspection.
- **FR-022**: The browser console MUST require username/password login and show the ring, per-node
  health, stored-key counts, hint counts, membership views, partitions, logs, and an audit trail
  of operator actions. The cluster address it connects to MUST be configurable (default: the local
  machine), so moving the cluster to another host needs no code change.
- **FR-023**: The console MUST have a separate metrics tab showing request throughput, read/write
  latency percentiles, availability, hint backlog, sibling/conflict counts, client retry counts,
  and convergence (how many key ranges still differ between replicas).
- **FR-024**: The system MUST provide a demo store page with a product list and cart that uses the
  store as described in FR-003/FR-004 and shows which nodes served each request.
- **FR-025**: The demo MUST provide controls to kill and restart a node, kill multiple nodes,
  partition the cluster into two groups and heal it, and corrupt one replica of a key. The default
  split MUST leave at least W nodes on each side; for any other split, the presenter MUST be warned
  that the side with fewer than W nodes cannot accept writes.
- **FR-026**: Every operator action (config change, node add/remove, failure injection) MUST be
  recorded in the audit trail with user, action, and time; operator actions via the CLI or API
  MUST therefore require the same credentials as the console. Shopper get/put requests need no
  login.

**Testing**

- **FR-027**: Each core mechanism (ring placement, quorum, vector clocks, reconciliation, hinted
  handoff, read repair, anti-entropy, gossip, failure detection, storage) MUST have automated
  tests.
- **FR-028**: Automated scenario tests MUST cover: killing one node at a time, killing several
  nodes at once, a two-way partition with writes on both sides, data corruption, and both
  syntactic (vector-clock) and semantic (cart-merge) reconciliation.

### Key Entities

- **Cart** (`CartRepresentation` in the design): The value stored under a shopper's key; a list of Items For Sale.
- **Item For Sale**: A product in a cart — id, name, price, quantity.
- **Versioned Record** (`Version` in the design): One stored version of a key's value — value,
  vector clock, request ID, timestamp and checksum, stored under its key. A copy held for another
  node is kept in a Hint.
- **Vector Clock**: A list of (node, counter) pairs describing a version's causal history.
- **Node**: A physical storage server — id, address, virtual positions, health state.
- **Ring / Virtual Node**: The hash space and the positions each node owns on it.
- **Membership Table**: A node's view of all nodes, their positions, health, and a version used
  for gossip merging.
- **Hint**: A record held by a substitute node for a write meant for an unreachable node, with
  delivery attempt count and next retry time.
- **Cluster Configuration**: N, R, W, virtual nodes per node, gossip and heartbeat intervals,
  vector clock size limit.
- **Audit Entry**: Who performed which operator action, when, and with what parameters.
- **Operator**: A person who logs into the console to observe and control the cluster.

## Success Criteria *(mandatory)*

### Measurable Outcomes

All targets are measured on the 5-node local demo cluster. A request counts as successful if the
client gets a successful response within the request deadline, including after automatic retries
through other nodes; timeouts and errors that remain after retries count as failures.

- **SC-001**: With any single node down, 100% of cart adds and 100% of cart reads succeed.
- **SC-002**: With any two of five nodes down, 100% of cart adds succeed (W=2).
- **SC-003**: Over a test run of at least 10,000 reads and 10,000 writes, at least 99.99% of reads and 99.99% of writes succeed
  while nodes are being killed and restarted one at a time.
- **SC-004**: 95% of reads complete in under 50 ms and 95% of writes in under 100 ms; 99% of all
  requests complete in under 250 ms under normal (no-failure) load.
- **SC-005**: The cluster sustains 1,000 requests per second for at least one minute without
  errors in the no-failure case.
- **SC-006**: After a node recovers or a partition heals, all replicas of all keys agree within
  60 seconds.
- **SC-007**: In the partition scenario, no item added on either side is lost after the merge.
- **SC-008**: A newly added node is known to every other node within 10 seconds, and a killed node
  is marked UNREACHABLE by every other node within 10 seconds.
- **SC-009**: A presenter can run every failure scenario in FR-025 from the demo page and see its
  effect in under 2 minutes per scenario, without using a terminal.
- **SC-010**: A classmate unfamiliar with the code can identify which component implements each
  Dynamo technique using the README in under 10 minutes.

## Assumptions

- `MASTER.md` is the team design document and source of truth. Where it is silent, follow
  the Dynamo paper; `jack design.md` supplies details that neither settles. Features found only in
  `jack design.md` (e.g. Loki/Tempo log and trace storage, simulated latency, a console workload
  generator) are out of scope.
- The tech stack follows the team design document (Java 21, Maven, JUnit, Docker, OpenTelemetry,
  Prometheus, Grafana); it is confirmed in the plan, not in this spec.
- "Lots of servers around the world" is simulated by a single-machine cluster of containers;
  real multi-datacenter deployment is out of scope.
- The SLO "99.999999% of add-to-cart succeeds" is treated as an aspiration; the measurable target
  in this project is SC-001–SC-003.
- The health state "RECOVERABLE" from the design notes is interpreted as RECOVERING (a node that is
  responding again but not yet confirmed healthy).
- Node health is decided by missed heartbeats and response time; defaults,
  all configurable, are a heartbeat every 1 s, SUSPECT after 3 consecutive misses or slow replies,
  and UNREACHABLE after 5 s without successful communication.
- Console login is a simple username/password check suitable for a class demo (credentials from
  configuration); no user management, roles, or production-grade security.
- The console is a static page that can be opened locally or hosted on GitHub Pages, and talks to
  the cluster API directly. The cluster runs on the presenter's machine by default. Running it on
  the team's own server, with viewers connecting over a private Tailscale network, is a possible
  later setup that must not be ruled out; exposing the cluster to the public internet is out of
  scope.
- The Dynamo paper reports availability as successful responses received by applications but does not
  say whether client retries count; counting the result after retries is this project's choice.
- Performance targets (SC-004, SC-005) are measured with 80% reads and 20% writes, evenly spread
  keys, and values up to 4 KB.
- Killing a node actually stops its process; it is not merely marked as down.
- Partitions and data corruption are simulated by the system's own failure-injection controls
  (blocking traffic between node groups, altering a stored value), not by real network faults.
- Deletes of whole carts are not required; removing items is done by writing a cart without them.
- Only one shopping-cart application uses the store; multi-tenant isolation is out of scope.
