# Amazon Dynamo Implementation

## 1. System Overview
A decentralized, leaderless key-value store prioritizing writes during partial failure, with causal versions and eventual convergence. Shopping carts are a motivating example, not an implemented business API.

## 2. Functional Requirements
GET and PUT, durable replica acknowledgment, concurrent versions, preference lists, sloppy quorum, membership gossip, reachability detection, persistent hinted handoff, repair, monitoring and control. Absolute availability is impossible when too few durable replicas are reachable.

## 3. High-Level Architecture
Java 21, Maven, five node processes, 128 virtual tokens per node, SHA-256 ring, N=3/R=2/W=2, configurable settings, HTTP over TCP, Docker Compose, independent persistent volumes. Any reachable member can coordinate. No permanent leader. A separate local console does not participate in the data path.

## 4. System Components
| Component | Design / implementation |
|---|---|
| Request coordinator | Parallel replica tasks, bounded executors, deadlines, per-request IDs; an ambiguous write returns 503. |
| Partitioning | Ordered hash ring, clockwise distinct physical members, extended fallback list. |
| Persistent storage | Length-framed serialized WAL, force before acknowledgment, replay and incomplete-tail truncation, synchronized mutation, periodic compaction. |
| Replication | N intended members, fallback per failed target; replica updates continue after quorum acknowledgment. |
| Quorum | Distinct nodes, configurable R/W, no silent reduction. Sloppy quorum is not linearizable. |
| Versioning | Vector clocks with persisted monotonic coordinator counter, causal context on PUT, siblings on GET. Same-coordinator writes are ordered by that counter; blind writes are not a full application-level conflict protocol. |
| Membership / gossip | Epoch plus author tie-break; persisted membership, seed list, periodic peer exchange. Operator serializes changes. |
| Failure detection | Local last contact observation, suspect after 3s, unreachable after 5s; no global failure agreement. |
| Hinted handoff | Durable fallback record and target, periodic retry, delete only after durable acknowledgment. |
| Anti-entropy | Deterministic 16-leaf Merkle digest per shared ownership; recursive subtree comparison and transfer of differing buckets. Read repair of responding intended replicas. Old ownership copies retained. |
| Network | Filtered serialized internal messages, shared token, bounded request bodies and RPC timeouts. |
| Concurrency | Separate HTTP, replica and scheduled background pools. Local WAL mutations serialized; no lock held across remote RPC. |

## 5. Request Lifecycles
PUT: validate → create causal version → locate preference list → parallel durable replica writes, substitute on failure → return when W responses succeed. Remaining tasks may continue. GET: query eligible replicas → wait for R → merge maximal versions → return context and siblings → schedule read repair. Failure: RPC failures trigger fallback, local reachability changes, hints accumulate. Recovery: replay WAL, gossip, deliver hints, repair via Merkle comparison.

## 6. SLIs and SLOs
Proposed targets, not measured results. Reference workload: five processes, 500 requests/s, 80% GET, 20% PUT, values ≤4 KiB, uniform keys, ten-minute window. Measure normal and failure intervals separately.

| Component | SLI / proposed SLO |
|---|---|
| Client API | successful valid operations ≥99.9%; GET p95 <50ms; PUT p95 <100ms |
| Coordinator | p99 completion <250ms |
| Partitioning | p99 lookup <1ms; key distribution within 30% expected |
| Storage | durable write p95 <20ms; restart recovery 100% of acknowledged replica writes |
| Replication | ≥99.9% keys reach N intended copies after stabilization |
| Quorum | zero false acknowledgments; p95 completion <75ms |
| Versioning | 100% tested causal comparisons correct |
| Gossip | p95 propagation <10s |
| Failure detection | p95 detection <6s; false positive observations <1% |
| Handoff | ≥99% hints delivered within 30s of recovery |
| Anti-entropy | converge within 60s under reference load after writes stop and network heals |
| Network | healthy RPC success ≥99.9% |
| Observability | metric freshness <10s |
| Console | status request p95 <500ms |

Only a subset of these SLIs is currently instrumented. A client-side workload harness is needed for true end-to-end availability including connection failures. GET 404 is a successful key lookup, not proof of global absence.

## 7. Observability
Custom application metrics are scraped directly by Prometheus. OpenTelemetry Java agent sends JVM/instrumented signals to the Collector using OTLP; Collector exports metrics to Prometheus, logs to Loki, traces to Tempo. Grafana provisions all three data sources and cluster panels. Prometheus alerts cover down nodes, slow PUTs, quorum errors and pending hints. Telemetry is outside the client critical path. Exact Java agent coverage and container stack require runtime validation. No customer values in intended metrics/logs; agent configuration must be reviewed before production use.

## 8. Control Console
Local browser UI, token-authenticated actions, hash-ring view, per-node health, stored-key and hint counts, GET/PUT with context, preference lookup, Compose start/stop, repair, handoff, membership join/remove and application-level partition/heal. Destructive actions request confirmation. Logs audit actions. Dynamic members must be launched separately; console and Prometheus use five fixed endpoints.

## 9. Failure Scenarios and Design Limitations
- Node loss: fallback and W acknowledgments; no success below W. Acknowledged copies can still all be lost in correlated failures.
- Partition: groups can write only if they meet W; siblings reconcile after healing. A read can miss a hinted copy.
- Coordinator crash: partial writes may survive. Request IDs are recorded, not a global deduplication protocol.
- Recovery: persistent hints and Merkle repair; periodic scans and large buckets may be expensive.
- Membership: gossip converges but no consensus or safe concurrent membership changes. Retained old copies and best-effort transfers are not a fully fenced rebalancing protocol. Removed nodes must remain reachable long enough to transfer data.
- Storage: WAL framing detects incomplete tails, not arbitrary corruption. Compaction holds the storage lock. Directory fsync, checksums, backups and disk-pressure guarantees remain future work.
- Hot keys and overload: bounded queues and deadlines help but HTTP backpressure and background rate limiting need stronger controls. Gossip sweeps may delay failure observations.
- Fault domains: five containers on one host are not five independent machines.
- Security: development token, no TLS, no production auth or tenant isolation. Internal serialization must be replaced for production use.
- No linearizability, multi-key transactions, global exactly-once, shopping-cart remove semantics or absolute availability guarantees.

## 10. Testing Strategy
JUnit: ring, vector clocks, WAL restart and hints, truncated tail. Multi-process smoke test: cross-node access, concurrent siblings, causal reconciliation, sloppy quorum, hint recovery, below-W rejection and restart persistence. Future tests: isolated anti-entropy repair, membership transitions, partition healing, disk exhaustion, W=1, high concurrency, collector outage and monitoring validation. Benchmark targets before claiming SLOs. See TEST-RESULTS.md.
