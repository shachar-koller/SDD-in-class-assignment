# Dynamo design

## Objectives

The application is a generic key-value store for an availability-oriented workload such as shopping-cart updates. A client can contact any active member. Every node can store data and coordinate requests, and the data path has no permanent leader. During failures, the system keeps serving the operations that can reach their configured quorum. Replicas may disagree temporarily. When connectivity returns, recovery delivers missing versions and retains concurrent values for the application to reconcile.

The prototype uses Go, a local bbolt database per process, and HTTP. Five nodes start by default, with a sixth available for membership experiments. The defaults are 128 virtual nodes per member, three owners per key, two valid responses for a read, and two durable acknowledgments for a write. Those parameters are shared across the cluster. Choosing `W=1` trades write durability during failures for the ability to accept writes with just one reachable process.

## Components

| Component | State and behavior |
| --- | --- |
| Request coordinator | The node receiving a client request validates the input, takes a routing snapshot, and fans out replica calls concurrently. A bounded number of client requests can be active per node. Local storage operations bypass loopback HTTP. |
| Partitioning | SHA-256 places keys and virtual nodes on the same sorted ring. A clockwise walk selects each physical member at most once. The first `N` nodes are the intended owners and the rest are fallbacks. A sorted immutable ring is built when the membership epoch changes. |
| Persistence | Each node stores owner records, hints, its membership snapshot, and its version actor in separate bbolt buckets. Writes compare and merge versions in one database transaction. Successful replica responses follow synchronous commits. The DB file and actor sequence survive ordinary process crashes. |
| Replication and quorum | The coordinator sends writes to all intended owners, then tries unused fallbacks for failed owner slots within the request deadline. Each distinct successful node counts once. Reads query intended owners first and look at fallbacks when some owners fail. |
| Versioning | The persisted writer identity and sequence generate vector clocks. Vector comparison drops an ancestor when another version dominates it and retains incomparable siblings. GET returns their component-wise union as client context. |
| Membership | An operator submits an add or remove to an active node with the epoch they inspected. The update is persisted before it becomes visible, and nodes exchange snapshots by heartbeat. Higher epochs win. Equal-epoch disagreement returns an error. Removed nodes remain in the membership history so returning nodes can catch up. |
| Failure detector | Each process uses its own heartbeat observations. A first failure marks a peer suspect, three consecutive failures mark it unreachable, and the first successful probe after that moves it through recovering. Reachability does not change the ring. The request path still tries intended owners since local health can be stale. |
| Hinted handoff | A fallback stores a version with the intended destination in the same durable record. It offers the value during sloppy reads. Delivery retries periodically and removes the hint only after the destination has committed. If placement changed, current owners receive the hint before it is removed. |
| Anti-entropy | Background workers compare SHA-256 summaries for the destination's keyspace. A root summarizes 64 deterministic bucket digests. Differences trigger per-bucket key manifests, then transfers for mismatched keys. Each source pushes its local versions. Old owners participate and can seed newly assigned owners. |
| Read repair | When a successful GET exposes a mismatch among responding intended replicas, the coordinator queues repair to those replicas. Queue overflow falls back to periodic anti-entropy. |
| Peer transport | Internal HTTP requests use JSON, a shared bearer token, pooled connections and short deadlines. Fault injection can block authenticated peer traffic in both directions at a node or add delay to its outgoing RPCs. |
| Observability | Prometheus scrapes each node's counters, histograms and gauges. OpenTelemetry propagates trace context from coordinators to peers, then exports sampled spans through the collector to Tempo. Grafana shows cluster metrics and supports trace inspection. Structured logs record quorum failures, peer state changes and administrative mutations. |
| Control console | A separate loopback web service queries node state and proxies authenticated commands. It shows the ring, keys, versions, membership, hints and maintenance activity. It can start and stop demo nodes, edit membership, inject faults, trigger repair and run workloads. Node stop and membership removal require confirmation. |

## Request lifecycles

**PUT.** The client sends up to 4,096 bytes. A context-bearing write extends the supplied vector. The coordinator commits its next sequence first, then attempts the primary replicas in parallel. Each failed owner can be substituted by a distinct fallback that persists a hint. Success requires at least `W` acknowledgments before the coordinator returns. The response can take longer than the first `W` replies because the attempt also fills replica slots while the deadline permits. If fewer than `W` nodes acknowledge, the response is `503` with an unknown outcome, including any acknowledged nodes and the proposed context. A network timeout can happen after a peer committed, and a coordinator crash can keep the client from seeing a successful result.

**GET.** The coordinator queries the intended owners in parallel. If any fail, it also asks fallbacks so it can include hinted versions in the result. A replica that responds with no value counts as a valid response. With at least `R` valid responses, the coordinator merges their versions and returns either siblings plus causal context or a `404` with an empty version set. With fewer responses it returns `503`. A successful read can enqueue repairs to intended owners that responded with missing or older versions.

**Conflicting writes.** For example, a client writes `apple` through one coordinator while another writes `pear` through a different coordinator without knowledge of the first write. Their clocks are incomparable, so recovery retains both. A later GET returns both values and a combined context. The application can submit `apple,pear` with that context and the new version supersedes both. A single actor's writes are ordered by its persisted counter. Applications that need item removal need a cart-specific merge rule.

**Failure and restart.** An isolated coordinator can still serve its side if it can reach enough distinct nodes. Other sides may progress through the same key independently. On restart, the node reopens durable versions, hints and membership, then resumes gossip, handoff and anti-entropy. The ordinary client does not need to wait for a full repair before using the recovered node.

**Membership change.** Start a new node with the existing seeds, submit its address to a current member, and allow gossip and repair to converge. An out-of-ring process can exchange recovery and membership traffic. It begins accepting client requests once it appears as an active member in its local epoch. An outgoing member keeps old copies and can continue to seed replacements while it is running. Continue to serve requests during movement and expect some temporary misses while ownership changes.

## SLIs and SLOs

The reference run uses five local processes, `N=3/R=2/W=2`, uniformly selected seeded keys, 80% GET, 20% PUT, and values up to 4 KiB. Individual targets are evaluated during steady state unless marked as a fault experiment. Results from a single machine describe the demo environment.

| Component | Indicator | Target and measurement |
| --- | --- | --- |
| Client service | Availability and throughput | At least 99.9% successful valid operations per method at 500 offered requests per second. A quorum-confirmed absence is a healthy GET for general monitoring. The seeded benchmark expects 200 for every operation. |
| Request coordinator | Per-method p95 and overall p99 | GET p95 under 50 ms, PUT p95 under 100 ms, and overall p99 under 250 ms. Use client timing and server histogram. |
| Partitioning | Ring lookup time and balance | Lookup p99 under 1 ms. Each node within 30% of the expected replica share for uniform keys. Time repeated ring lookups and compare node key counts before a rebalance. |
| Persistence | Commit time and process-crash retention | Replica commit p95 under 20 ms. Recover all sampled locally durable records after a process crash. Use the storage histogram and reopen tests. |
| Replication | Healthy owner coverage | At least 99.9% of sampled keys on all intended owners after convergence. Inspect each sampled key on all owners. |
| Quorum | Latency and acknowledgment correctness | Successful quorum p95 under 75 ms. Zero successes below the configured count in fault tests. Inspect the quorum histogram and write acknowledgments. |
| Versioning | Causal comparison correctness | All tested ancestor, concurrent, duplicate and merged-clock cases pass. |
| Membership and gossip | Epoch propagation | All reachable nodes learn an operator change within 10 seconds. Poll each node's membership epoch. |
| Failure detector | Observation delay | A stopped peer becomes unreachable in under six seconds under healthy links. Poll local peer state from the remaining nodes. |
| Hinted handoff | Time to drain | Deliver at least 99% of a 100-hint backlog within 30 seconds after recovery. Compare durable queue size and inspect target copies. |
| Anti-entropy and read repair | Time to converge | Repair 100 changed keys within 60 seconds after restoration under reference load. Check local copies before client GETs in the anti-entropy experiment. |
| Peer transport | Healthy RPC success | At least 99.9% success on peer calls to running configured members. Use the RPC counters during steady state. |
| Observability | Scrape and trace freshness | Prometheus observes samples within 10 seconds and a sampled trace is queryable within 30 seconds. Compare timestamps against a controlled request. |
| Console | Request responsiveness | State and key inspection p95 under 500 ms locally. Measure process start/stop separately. |

## Failure review and limits

- **Sloppy quorum overlap.** With disjoint fallback sets, a read can miss an acknowledged write and temporarily return old data or 404, even when `R + W > N`. Availability can fall below the quorum target in a minority partition. Read-your-writes and linearizable reads would require additional coordination.
- **Host and disk failures.** Each demo node has an independent database and a separate volume, with all five on one host. Loss of that host, correlated volume loss, or loss of every acknowledged copy can lose data. The automated durability check kills processes. Power interruption, disk corruption and filesystem recovery require separate tests.
- **Retried writes.** Repeated peer writes with identical version data are idempotent. A client retry through another coordinator creates another version. Applications can read and reconcile after an uncertain outcome.
- **Membership arbitration.** Epoch checks serialize edits at one coordinator. Concurrent edits through different nodes can create two snapshots at the same epoch. Resolve those with a later operator-directed epoch and wait for gossip. Nodes retain old copies after rebalancing. Production rebalancing would add transfer checkpoints, a safe replica retirement rule and a membership consensus or merge protocol.
- **Metadata and recovery cost.** Clocks are limited to 128 actors per write. Many reinstalls, long partitions and hot keys can grow metadata and sibling counts. Persisted hints are retried without expiry. Repair scans local values and compares small digest buckets. A large production dataset would use incremental Merkle trees, paginated manifests, disk capacity controls and recovery rate limits.
- **Admission and timeouts.** The client coordinator and peer connection pools are bounded. The default RPC timeout is 175 ms and the request coordination budget is 750 ms. An in-flight durable commit can complete after its caller times out. A local disk stall can delay a handler and other writes.
- **Deployment trust.** The demo uses a shared admin and peer token, plain HTTP, loopback-published service ports, and trusted membership origins. Exposing the system outside the demo host would require authenticated clients and peers, TLS, per-operator authorization, rate limiting, and isolated management endpoints. Logs stay in the process log or Docker logs. Metrics and trace history in the demo are disposable.
- **Telemetry outages.** The metrics scrape and asynchronous trace exporter are outside quorum decisions. Node operations continue if the console, Grafana, Prometheus or collector is unavailable. Alert rules are evaluated in Prometheus without a notification destination.

## Verification

`go test -race ./...` checks the ring, clock comparisons, and durable store reopen. `python3 tests/smoke.py` runs real processes and checks binary data, quorum failures, node crashes, persisted hints, a healed partition with sibling reconciliation, stand-alone anti-entropy repair, topology changes, authorization and metrics. The Docker deployment exposes ten Grafana panels and three Prometheus alerts, with traces available through Grafana's Tempo datasource. The console was checked in Chrome against the running cluster with a sample PUT and GET.

### Ten-minute steady-state run

Docker Desktop on macOS ARM64 ran five nodes at the default quorum. The client scheduled 300,000 operations over 600 seconds, using 256 uniformly selected seeded keys, 4 KiB values and a 32-request concurrency limit.

| SLI | Target | Measured |
| --- | --- | --- |
| GET p95 | < 50 ms | 5.22 ms |
| PUT p95 | < 100 ms | 8.93 ms |
| Overall p99 | < 250 ms | 18.24 ms |
| GET success among scheduled requests | ≥ 99.9% | 99.872% |
| PUT success among scheduled requests | ≥ 99.9% | 99.859% |
| Completed requests per second | ≥ 500 | 499.35 |

Every one of the 299,609 requests sent received HTTP 200. The load driver hit its concurrency limit and skipped 391 scheduled requests, so this run fell short of the scheduled availability and throughput targets. Latency percentiles use requests that were sent.

A separate 30-second run with up to 96 requests in flight and 128 seeded keys completed all 15,750 scheduled operations at 525 requests per second. GET p95 was 5.46 ms, PUT p95 was 8.58 ms, and overall p99 was 9.85 ms. The shorter run confirms headroom at the higher concurrency setting.

### Recovery observations

| Check | Observed on the local host |
| --- | --- |
| Process stopped and peer status observed | All four remaining nodes marked the stopped peer unreachable within 2.93 s |
| Durable hint backlog | All 100 hints delivered and checked on the intended node within 2.09 s of restarting it |
| Anti-entropy with an empty database | All 100 keys restored in 2.39 s using accelerated smoke-test intervals, without any client GET |
| Trace path | Tempo returned the request span and its replica RPC spans |
| Ring distribution during the load run | Five nodes held 138 to 166 copies each for the seeded workload and the console test key, within 11% of an equal share |

These are individual recovery experiments. Join-time distributions, repeated recovery under sustained load, and host power-loss durability remain unmeasured.

## References

- [Dynamo: Amazon’s Highly Available Key-value Store](https://www.amazon.science/publications/dynamo-amazons-highly-available-key-value-store)
- [Spec Kit Quickstart](https://github.github.com/spec-kit/quickstart.html)
