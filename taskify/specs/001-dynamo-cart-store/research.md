# Research: Dynamo-Style Shopping Cart Store

Paper facts were checked against the
[published text](https://www.allthingsdistributed.com/2007/10/amazons_dynamo.html).

## R1. Runtime and libraries

- **Decision**: Java 21, JDK `HttpServer` and `HttpClient` with virtual threads, Jackson, OpenTelemetry SDK, JUnit 5.
- **Rationale**: `MASTER.md` fixes Java 21, Maven and JUnit. Virtual threads allow simple blocking code.
- **Alternatives considered**: Spring Boot (hides the mechanisms, heavier); gRPC (extra tooling).

## R2. Ring

- **Decision**: MD5 to a 128-bit position, 128 virtual positions per node at `MD5("<nodeId>#<i>")`, kept in a
  `TreeMap`. Walk clockwise and skip positions of nodes already chosen.
- **Rationale**: The paper uses MD5 and skips repeated physical nodes. Computed positions mean gossip only
  carries the node ID and position count.
- **Alternatives considered**: Fixed equal-sized partitions (the paper's later strategy; better balance, but harder to explain).

## R3. Quorum and timeouts

- **Decision**: Contact the first N healthy nodes at once and reply after R or W valid answers. Defaults:
  300 ms per replica before trying a substitute, 1 s per coordinated request, 3 s overall for the client.
  The first two are in `ClusterConfig`; the last is a client setting. UNREACHABLE nodes are skipped; SUSPECT nodes are still tried.
- **Write result**: success, confirmed failure (nothing was stored), or outcome unknown (something may have been stored).
- **Alternatives considered**: Strict quorum (rejects writes that Dynamo accepts).

## R4. Versioning

- **Problem**: Two clients read the same cart and both write through node A. Plain clocks give `A:2` then
  `A:3`, so the second appears to replace the first and an item is lost.
- **Decision**: A version stores its **context** (clock of everything the writer had seen) and its **dot**
  (the single node and counter that created it). X is obsolete only if another version's context covers X's dot.
  - The coordinator saves locally first, then replicates its full set of current versions for the key.
  - Counters come from one node-wide sequence that never repeats, even after a restart.
  - A node uses a one-off name in the clock instead of its own when it is a substitute. It may be missing
    earlier versions, so its own name could wrongly imply it had seen them.
  - A node that may have lost versions takes a new storage ID, which is part of its clock name, for all later
    writes. This happens with an empty disk, a corrupted copy, or after giving key ranges away.
- **Truncation**: Above 10 entries, drop the entry with the oldest timestamp, as in the paper. The effect can
  be an extra sibling, never a silent loss. This is the only use of timestamps in versioning.
- **Alternatives considered**: Plain clocks (loses writes); one clock entry per client (clocks grow quickly).

## R5. Duplicate requests

- **Decision**: Each key remembers its last 20 request IDs. A replica that has already applied an ID acknowledges
  without applying it again. If two coordinators handled the same request, replicas keep one copy, chosen the
  same way everywhere, whose context covers both dots.
- **Limit**: A very late duplicate can still appear as a sibling. The cart merge handles it without losing items.

## R6. Reads during multiple failures

- **Problem**: With two of a key's three home nodes down, two empty substitutes could answer first and make an
  existing cart look empty.
- **Decision**: "I don't have it" from a substitute does not count towards R. If R cannot be reached, the read
  returns an error that includes any versions found.
- **Cart adds**: `CartService` may continue an add using that partial result, or an empty cart if none was
  found. The write becomes a sibling of anything missed and is merged later. This keeps adds working with two
  nodes down (SC-002) while the read itself is still reported honestly.

## R7. Storage

- **Decision**: One append-only log per node. Each line holds a CRC32 and a JSON record. Writes arriving
  together share one disk flush. The index is in memory; the log is rewritten and atomically swapped at
  64 MB. On startup an incomplete last line is dropped; other bad records are treated as missing.
- **Alternatives considered**: SQLite or RocksDB (hide recovery); one file per key (slow flushes).

## R8. Membership and failure detection

- **Decision**: Gossip with one random peer every second. The newer (incarnation, version) entry wins.
  Seeds are configured. Joining and leaving are explicit operator actions, one at a time.
- **Health is local**: SUSPECT after 3 missed or slow heartbeats (over 500 ms), UNREACHABLE after 5 s without
  contact, RECOVERING on the next reply, ALIVE after 3 good replies. Peers' views are gossiped for display only.
- **Settings**: N, R, W and intervals form one versioned record that spreads by gossip. Ties break by node ID.
  During a partition each side may temporarily use different settings.
- **Alternatives considered**: ZooKeeper or Raft (adds a leader); fully random joins (the paper prefers explicit changes).

## R9. Adding and removing nodes

- **Join**: The new node is JOINING. Old owners still serve its ranges and also copy new writes to it, without
  counting them towards W. After the transfer it becomes ACTIVE. Old copies go only after the new owners confirm.
- **Leave**: A live node is LEAVING while it hands over its data, then REMOVED. A dead node is REMOVED at once
  and anti-entropy rebuilds the missing copies.
- **Checks**: Refuse a removal that leaves fewer than N nodes, or a second change while one is running.

## R10. Recovery

- **Hints**: Stored on disk; retried after 1, 2, 4, 8, then every 10 seconds, and at once when the target
  recovers. Hints for a removed node go to the key's current owners.
- **Anti-entropy**: One tree of 16 leaf buckets per key range, as in the paper. Every 5 s a node compares with
  the next peer in turn, so all four peers are covered in about 20 s, inside the 60 s target.
- **Read repair**: After replying, wait briefly for remaining answers, then update stale home replicas.

## R11. Console, login and hosting

- **Decision**: Plain HTML and JavaScript, served locally by the control service or by GitHub Pages. HTTP Basic credentials, set through environment variables, are
  checked by every node and by the control service. The console polls every second.
- **Why Basic**: Any node can check it without shared sessions, and the CLI, API and console behave the same.
  Traffic stays on the local machine, or goes over HTTPS through Tailscale.
- **Internal calls** carry a shared cluster secret, because node ports are reachable from the host.
- **GitHub Pages to localhost**: Chrome asks for
  [Local Network Access permission](https://developer.chrome.com/blog/local-network-access) when a public site
  contacts the local machine. Not yet tested here, so it is checked once the pages are published.
- **Tailscale later**: [`tailscale serve`](https://tailscale.com/docs/features/tailscale-serve) can put HTTPS in
  front of local ports without public exposure. Only the address setting and allowed page origin change.

## R12. Failure injection

- **Kill and restart**: The control service runs `docker kill` and `docker start` on known node names.
- **Add**: node6 to node8 use a Compose profile named `spare`, so a normal start skips them. They are created
  once with `docker compose --profile spare create node6 node7 node8`; adding a node then only starts one.
- **Partition**: Nodes refuse internal traffic from the other group. Operators can still reach every node.
- **Corruption**: Bytes of one stored value are changed without updating its checksum.

## R13. Metrics

- **Decision**: Nodes send OpenTelemetry metrics to a collector, which Prometheus reads and Grafana displays. The
  metrics tab gets fixed queries through the control service and links to Grafana.
- **Availability**: Clients report each final outcome and attempt count to a node in the background, because a node
  cannot see whether a later retry succeeded. The load test's own count is the official SC-001 to SC-003 result.
- **Convergence**: Each node reports how many of its key ranges differed from a peer in its latest completed
  anti-entropy comparisons. The cluster has converged when every reachable node reports 0.
- **Out of scope**: Loki, Tempo and simulated latency. Logs shown in the console come from each node's recent events.

## R14. Tests

- **Decision**: Unit tests for each class; cluster tests run 5 real nodes on random ports in one JVM with short
  intervals; scripts repeat the scenarios on Docker with real kills.
- **Alternatives considered**: Testcontainers (slower, and needs Docker for every test run).
