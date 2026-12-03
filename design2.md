# Amazon Dynamo Implementation

## 1. System Overview

Our system will be an implementation of Amazon Dynamo, a decentralized, highly available, distributed key-value storage system.

The primary objective is to maximize availability, particularly for write operations, while maintaining durability and eventual consistency across multiple nodes.

The system is designed around the example of an e-commerce shopping cart. Customers should be able to add items to their shopping carts even when individual servers fail, network partitions occur, or replicas temporarily contain inconsistent data.

Rather than requiring immediate consistency across every replica, the system will allow temporary inconsistencies and reconcile them over time.

The system will have no permanent leader and no single point of failure in its core storage architecture.

## 2. Functional Requirements

- Support GET and PUT operations on key-value pairs.
- Prioritize write availability over strong consistency.
- Continue processing requests during individual node failures whenever sufficient healthy nodes remain reachable.
- Distribute data across multiple physical nodes.
- Replicate data to prevent data loss.
- Persist acknowledged writes to disk.
- Support concurrent reads and writes.
- Detect and preserve conflicting versions of data.
- Allow clients to reconcile conflicting versions.
- Automatically detect unavailable nodes.
- Automatically recover replicas when failed nodes return.
- Support adding and removing nodes without shutting down the entire cluster.
- Eventually synchronize inconsistent replicas.
- Provide real-time system monitoring.
- Provide an administrative interface for controlling and testing the system.

Absolute availability cannot be guaranteed under every possible failure scenario. For example, if all nodes are unavailable or the required write quorum cannot be reached, the system must report a failure rather than falsely acknowledge a write.

## 3. High-Level Architecture

The system will consist of multiple independent nodes communicating over a network. Each node will run the same software and will be capable of storing data, coordinating requests, and communicating with other nodes.

There will be no permanent leader or centralized request coordinator.

### Initial Configuration

| Parameter | Configuration |
|---|---|
| Programming language | Java |
| Build system | Maven |
| Initial physical nodes | 5 |
| Virtual nodes per physical node | 128 |
| Replication factor (N) | 3 |
| Read quorum (R) | 2 |
| Write quorum (W) | 2 |
| Consistency model | Eventual consistency |
| Client communication | HTTP REST API |
| Internal communication | HTTP over TCP |
| Storage | Persistent local storage |
| Deployment | Docker Compose |
| Testing | JUnit |
| Monitoring | OpenTelemetry, Prometheus, Grafana |

All cluster configuration parameters should be configurable rather than hardcoded.

Each node will contain the following services:

- Request Coordinator
- Partitioning Manager
- Persistent Storage Engine
- Replication Manager
- Quorum Manager
- Versioning Manager
- Membership and Gossip Service
- Failure Detector
- Hinted Handoff Manager
- Anti-Entropy Service
- Network Communication Layer
- Observability Service

Clients may connect to any available node. The receiving node will determine the appropriate replicas and coordinate or forward the request.

Background services will operate independently from client request processing so that synchronization and recovery operations do not unnecessarily delay requests.

## 4. System Components

### 4.1 Request Coordinator

The Request Coordinator is responsible for managing incoming client requests and coordinating communication between replicas.

Any node in the system can coordinate a request. A coordinator is selected on a per-request basis rather than through leader election.

Responsibilities:

- Receive and validate GET and PUT requests.
- Assign a unique request identifier.
- Determine the preference list for the requested key.
- Coordinate or forward requests to the appropriate nodes.
- Send replica requests concurrently.
- Collect replica responses.
- Determine whether the required quorum has been satisfied.
- Return results to the client.
- Handle timeouts, retries, and unavailable replicas.

Each request will have a configurable deadline. A coordinator must not wait indefinitely for an unavailable replica.

The coordinator will use bounded thread pools to handle concurrent requests and prevent resource exhaustion.

If a coordinator fails during a request, the client may retry through another available node. Persistent request identifiers will be used to minimize duplicate processing of retried writes.

A timed-out write may have been partially applied. The client must therefore distinguish between a confirmed failure and an unknown operation outcome.

### 4.2 Partitioning

The system will use consistent hashing to distribute keys across physical nodes.

Both keys and virtual nodes will be assigned positions on a logical hash ring using a deterministic hash function.

Each physical node will own multiple virtual nodes. Virtual nodes improve load distribution and reduce the amount of data that must be transferred when cluster membership changes.

To determine where a key belongs:

1. Hash the key.
2. Locate its position on the hash ring.
3. Traverse the ring clockwise.
4. Identify the first N distinct physical nodes.
5. Construct an ordered preference list containing the primary replicas and additional fallback nodes.

The hash ring must ensure that multiple virtual nodes belonging to the same physical server are not counted as independent replicas.

The ring will be represented using a NavigableMap or equivalent ordered data structure, allowing efficient lookup of the next virtual node.

Responsibilities:

- Distribute data evenly across nodes.
- Maintain the hash ring.
- Generate preference lists.
- Support node additions and removals.
- Minimize data movement during membership changes.
- Coordinate ownership transitions.

Membership changes will trigger background data transfers. Existing copies will not be deleted until replacement replicas have confirmed successful persistence.

Temporary node failures will not automatically change permanent partition ownership.

### 4.3 Persistent Storage

Every physical node will contain its own local persistent storage engine.

The storage engine will maintain key-value pairs along with their associated version information.

A stored record will contain:

- Key
- Value
- Vector clock
- Request identifier
- Timestamp
- Optional hinted handoff metadata

A key may contain multiple concurrent versions.

The initial implementation will use an in-memory index backed by a persistent append-only write-ahead log.

Before acknowledging a successful replica write, the storage engine must persist the record to durable storage.

Responsibilities:

- Store and retrieve key-value pairs.
- Preserve concurrent versions.
- Ensure thread-safe access.
- Persist writes before acknowledgement.
- Recover stored data following a restart.
- Compact the write-ahead log.
- Detect corrupted or incomplete records.

Concurrency will be managed through concurrent data structures and per-key synchronization.

Operations that compare existing versions and insert new versions must be atomic for an individual key.

If a node experiences a disk failure, it must not acknowledge writes that it could not persist.

### 4.4 Replication

Each key will normally be replicated across N distinct physical nodes.

With the initial configuration of N = 3, every key should ultimately have copies on three intended physical nodes.

Replication will occur concurrently to reduce request latency.

Responsibilities:

- Identify the intended replicas for a key.
- Forward write requests to replicas.
- Collect durable write acknowledgements.
- Retry unsuccessful replication operations.
- Maintain multiple versions where necessary.
- Support temporary replica substitution.
- Repair inconsistent replicas.

The system will use sloppy quorum replication.

If an intended replica is unavailable, the coordinator may send the write to another available physical node from the extended preference list.

The substitute node will temporarily store the data with information identifying its intended destination.

Replica placement must prioritize different physical nodes and, where possible, different failure domains.

Replication is not considered complete merely because the coordinator has returned a successful response. Remaining replica updates may continue asynchronously.

### 4.5 Quorum Management

Quorum Management determines how many successful replica responses are required before an operation can be acknowledged.

The system will use three configurable parameters:

- N: Number of intended replicas.
- R: Minimum number of successful replica responses required for a read.
- W: Minimum number of durable replica acknowledgements required for a write.

The default configuration will be:

N = 3, R = 2, W = 2.

A write will be successful once W distinct physical nodes have durably stored the requested version.

A read will be successful once R distinct eligible replicas have responded.

The coordinator will attempt to contact N available replicas concurrently but may respond once the required quorum has been reached.

The system will allow W = 1 as an optional availability-oriented configuration. This increases write availability but reduces durability because an acknowledged write may initially exist on only one physical node.

The system must never silently reduce the configured quorum.

When the required quorum cannot be reached before the request deadline, the operation will return an appropriate error or unknown-outcome response.

Although R + W > N encourages overlapping read and write sets, sloppy quorums and concurrent operations mean that the system does not guarantee strong consistency.

### 4.6 Versioning

The system will use vector clocks to represent causal relationships between versions of a value.

A vector clock consists of node identifiers and associated counters.

Example:

Version A: {Node1: 2, Node2: 1}

Version B: {Node1: 2, Node2: 2}

Version B causally succeeds Version A because every counter is greater than or equal to its corresponding counter in Version A, and at least one counter is greater.

Concurrent versions may appear as follows:

Version A: {Node1: 3, Node2: 1}

Version B: {Node1: 2, Node2: 2}

Neither version causally succeeds the other. Both versions must therefore be preserved.

Responsibilities:

- Generate vector clocks for new writes.
- Increment the coordinating node's counter.
- Compare vector clocks.
- Identify obsolete versions.
- Detect concurrent versions.
- Merge causal context.
- Preserve unresolved conflicts.

GET requests will return all non-obsolete versions and their associated causal context.

PUT requests will accept causal context from the client. The coordinator will use this context to construct the new version.

For the initial shopping cart demonstration, the client may reconcile concurrent additions by combining items from conflicting versions.

Item removal requires additional conflict-resolution rules to prevent removed items from unintentionally reappearing.

The generic storage system will not automatically merge arbitrary values because it cannot determine their application-specific meaning.

Physical timestamps will be used for monitoring and metadata, not as the primary mechanism for determining causal ordering.

### 4.7 Membership and Gossip

The system will maintain distributed membership information using a gossip protocol.

Each node will maintain a local membership table containing:

- Node identifier
- Network address
- Virtual node assignments
- Membership status
- Incarnation number
- Membership version
- Last successful communication time

At configurable intervals, each node will select another node and exchange membership information.

New membership information will gradually propagate throughout the cluster.

Responsibilities:

- Discover cluster members.
- Propagate membership changes.
- Support joining and leaving the cluster.
- Maintain consistent hash ring configurations.
- Reject outdated membership information.
- Detect and resolve conflicting membership updates.

New nodes will initially contact one or more configured seed nodes.

Seed nodes are used for discovery and will not act as permanent leaders.

Permanent membership changes will be initiated through explicit administrative operations.

Temporary connectivity failures must not be interpreted as permanent node removal.

Membership changes will be serialized by the administrative layer in the initial implementation to reduce conflicting ownership transitions.

### 4.8 Failure Detection

Each node will independently monitor the reachability of other nodes.

Failure detection will use periodic heartbeat or ping messages in addition to information gathered from normal request communication.

Proposed initial configuration:

- Heartbeat interval: 1 second
- Suspicion threshold: 3 consecutive missed heartbeats
- Unavailable threshold: 5 seconds without successful communication

Node health states:

- ALIVE
- SUSPECT
- UNREACHABLE
- RECOVERING

Responsibilities:

- Detect unreachable nodes.
- Identify nodes experiencing communication failures.
- Prevent requests from unnecessarily waiting on failed replicas.
- Notify the replication and hinted handoff managers.
- Detect when previously unavailable nodes return.

Failure detection is based on local observations. Different nodes may temporarily disagree about whether another node is reachable.

A node that is unreachable from one part of the cluster may remain reachable from another part.

Failure detection must therefore distinguish between network reachability and permanent membership status.

False failure detections will be mitigated through repeated checks, configurable thresholds, and continued attempts to communicate with suspected nodes.

### 4.9 Hinted Handoff

Hinted Handoff provides temporary recovery when intended replicas are unavailable.

If a write cannot reach an intended replica, the coordinator will select an available substitute node.

The substitute node will store the value together with a hint identifying the intended replica.

Example:

- Key A should be replicated on Nodes 1, 2, and 3.
- Node 3 becomes unavailable.
- The write is stored on Nodes 1, 2, and 4.
- Node 4 stores a hint identifying Node 3 as the intended destination.
- When Node 3 recovers, Node 4 transfers the version to Node 3.

Responsibilities:

- Persist hinted records.
- Track intended replica destinations.
- Detect when destination nodes recover.
- Retry handoff operations.
- Transfer stored versions.
- Remove hints only after successful durable acknowledgement.

Hinted records must survive substitute-node restarts.

Retries will use exponential backoff to prevent excessive network traffic.

If a substitute node fails before completing its handoff, the remaining replicas and anti-entropy service will be responsible for restoring replication where sufficient copies remain.

Hints will not be silently discarded when they exceed an age threshold. Excessively old hints will generate monitoring alerts and require recovery or ownership reconciliation.

### 4.10 Anti-Entropy

The Anti-Entropy Service will periodically identify and repair inconsistencies between intended replicas.

The system will use Merkle trees to compare replica contents efficiently.

Each node will maintain Merkle trees for the token ranges it is responsible for storing.

Merkle tree leaf hashes will represent keys and their complete sets of non-obsolete versions.

The synchronization process will operate as follows:

1. Two replicas identify a shared key range.
2. The nodes exchange Merkle tree root hashes.
3. Matching roots indicate matching contents.
4. If roots differ, the nodes recursively compare child hashes.
5. The nodes identify keys containing inconsistent versions.
6. Missing versions are transferred between replicas.
7. Vector clocks determine which versions should be preserved.
8. The affected Merkle tree hashes are updated.

Responsibilities:

- Identify inconsistent replicas.
- Restore missing data.
- Reconcile obsolete versions.
- Preserve concurrent versions.
- Recover from missed replication operations.
- Repair inconsistencies not resolved by hinted handoff.

Merkle trees must use identical range boundaries, deterministic serialization, and consistent hashing procedures to ensure accurate comparisons.

Anti-entropy will run periodically in the background using bounded resource consumption.

Read repair will also be supported. If a GET operation discovers that one of the responding intended replicas contains obsolete or missing versions, the coordinator will schedule an asynchronous repair.

The combination of hinted handoff, read repair, and anti-entropy will allow replicas to converge after failures and network partitions, assuming communication is restored and updates eventually stop.

### 4.11 Network Communication

The Network Communication Layer will handle communication between nodes and between clients and nodes.

Client-facing endpoints:

- GET /kv/{key}
- PUT /kv/{key}
- GET /health

Internal endpoints:

- POST /internal/read
- POST /internal/write
- POST /internal/gossip
- POST /internal/heartbeat
- POST /internal/handoff
- POST /internal/anti-entropy
- POST /internal/transfer

Responsibilities:

- Serialize and deserialize messages.
- Maintain reusable network connections.
- Apply connection and request timeouts.
- Handle malformed messages.
- Propagate request identifiers and trace context.
- Retry appropriate operations.
- Limit concurrent network operations.
- Prevent unbounded request queues.

Internal and administrative endpoints must not be publicly accessible without authentication.

The initial deployment will use an isolated Docker network.

### 4.12 Concurrency and Resource Management

Each node will process client requests while simultaneously performing replication, membership updates, hinted handoff, and anti-entropy.

Separate bounded executors will be used for:

- Client request processing
- Replica communication
- Gossip and failure detection
- Background recovery
- Anti-entropy

Background operations must not consume all available resources and prevent normal client requests from completing.

The system will avoid holding storage locks while waiting for network responses.

Concurrent updates to the same key will be synchronized locally, while distributed conflicts will be handled through vector clocks.

When the system approaches resource limits, it will apply backpressure and reject excess requests rather than allowing unbounded memory consumption.

## 5. Request Lifecycles

### 5.1 PUT Request

1. A client sends a PUT request to an available node.
2. The receiving node validates the request.
3. The node identifies the key's preference list.
4. An appropriate node coordinates the write.
5. The coordinator constructs a new vector clock using the client's causal context.
6. The coordinator selects available intended replicas and substitutes when necessary.
7. The write is sent concurrently to the selected replicas.
8. Each replica compares the received version with its existing versions.
9. Each replica persists the appropriate versions.
10. Each successful replica returns an acknowledgement.
11. Once W acknowledgements are received, the coordinator returns success.
12. Remaining replication and repair operations continue in the background.

### 5.2 GET Request

1. A client sends a GET request to an available node.
2. The receiving node determines the key's preference list.
3. The coordinator sends read requests to eligible replicas concurrently.
4. Replicas return their stored versions or indicate that the key is absent.
5. The coordinator waits for R valid replica responses.
6. The coordinator compares the returned vector clocks.
7. Obsolete versions are removed from the result.
8. Concurrent versions are preserved.
9. The result and causal context are returned to the client.
10. Read repair is scheduled when inconsistent responding replicas are identified.

### 5.3 Node Failure

1. A node becomes unreachable.
2. Other nodes detect communication failures.
3. The failed node is locally marked as unavailable.
4. Coordinators attempt to use additional nodes from the preference list.
5. Substitute nodes store hinted replicas.
6. Client operations continue when configured quorums remain achievable.

### 5.4 Node Recovery

1. A previously unavailable node restarts or becomes reachable.
2. The node recovers its locally persisted data.
3. The node exchanges membership information.
4. Other nodes detect its recovery.
5. Pending hinted handoffs are transferred.
6. Anti-entropy identifies remaining inconsistencies.
7. Missing versions are synchronized.
8. The node resumes normal operation.

## 6. SLIs and SLOs

Service Level Indicators (SLIs) are measurable characteristics of the system.

Service Level Objectives (SLOs) define the desired performance and reliability of those characteristics.

### 6.1 System-Level SLOs

| SLI | SLO |
|---|---|
| Write availability | At least 99.9% |
| Read availability | At least 99.9% |
| GET latency | p95 under 50 ms |
| PUT latency | p95 under 100 ms |
| Request completion latency | p99 under 250 ms |
| Throughput | At least 500 requests/sec |
| Single-node failure tolerance | Continue serving reads and writes |
| Acknowledged write durability | No lost acknowledged writes under a single-node failure with W = 2 |
| Eventual convergence | Within 60 seconds after recovery under the reference workload |

### 6.2 Component-Level SLOs

| Component | SLI | SLO |
|---|---|---|
| Request Coordinator | Successful requests | At least 99.9% |
| Partitioning | Key lookup latency | p99 under 1 ms |
| Partitioning | Data distribution | Each node within 30% of its expected share under uniform keys |
| Persistent Storage | Durable write latency | p95 under 20 ms |
| Persistent Storage | Acknowledged writes recovered after restart | 100% |
| Replication | Keys with all intended replicas after stabilization | At least 99.9% |
| Quorum Management | Quorum completion latency | p95 under 75 ms |
| Quorum Management | Incorrect success acknowledgements | Zero |
| Versioning | Correct causal comparisons | 100% of tested cases |
| Membership and Gossip | Membership propagation time | p95 under 10 seconds |
| Failure Detection | Failure detection time | p95 under 6 seconds |
| Failure Detection | False-positive detection rate | Under 1% of healthy-node observation intervals |
| Hinted Handoff | Pending hints delivered after recovery | At least 99% within 30 seconds |
| Anti-Entropy | Replica convergence time | Within 60 seconds after connectivity is restored |
| Network Communication | Healthy-network RPC success rate | At least 99.9% |
| Observability | Telemetry freshness | Under 10 seconds |
| Control Console | Administrative request latency | p95 under 500 ms |

### 6.3 Measurement Conditions

Performance SLOs will initially be evaluated under the following conditions:

- Five physical node processes
- N = 3, R = 2, W = 2
- 500 requests per second
- 80% reads and 20% writes
- Uniformly distributed keys
- Values up to 4 KB
- Ten-minute measurement window following warm-up

Availability will be calculated as successful valid client operations divided by total valid attempted operations.

Timeouts, server errors, and quorum failures will count against availability.

Failure scenarios will be measured separately from normal operating conditions.

These objectives are initial engineering targets and must be validated through benchmarking. They may be adjusted based on hardware limitations and experimental results.

## 7. Observability

The system will integrate OpenTelemetry, Prometheus, and Grafana to provide visibility into its internal operations.

The observability layer must monitor both individual nodes and the overall cluster.

### 7.1 OpenTelemetry

OpenTelemetry will be integrated into every node to generate metrics, traces, and structured logging information.

Metrics will measure numerical characteristics of system operation.

Traces will follow requests across multiple nodes and services.

Logs will capture important system events and errors.

Each client request will have a trace identifier that is propagated through internal communication.

Example distributed trace:

- Client PUT request
- Request Coordinator
- Partition lookup
- Replica write to Node 1
- Replica write to Node 2
- Replica write to Node 3
- Quorum completion
- Client response

This will allow slow requests and replication failures to be investigated.

Telemetry exporting must operate asynchronously and must not prevent the storage system from functioning when the observability infrastructure is unavailable.

### 7.2 Prometheus

Prometheus will collect and store time-series metrics exposed through the OpenTelemetry Collector.

Prometheus will scrape the collector's metrics endpoint at configurable intervals.

Example metrics:

| Metric | Type |
|---|---|
| dynamo_requests_total | Counter |
| dynamo_request_duration_seconds | Histogram |
| dynamo_request_failures_total | Counter |
| dynamo_replication_attempts_total | Counter |
| dynamo_replication_failures_total | Counter |
| dynamo_quorum_failures_total | Counter |
| dynamo_stored_keys | Gauge |
| dynamo_version_conflicts_total | Counter |
| dynamo_pending_hints | Gauge |
| dynamo_handoff_completed_total | Counter |
| dynamo_handoff_duration_seconds | Histogram |
| dynamo_gossip_messages_total | Counter |
| dynamo_reachable_nodes | Gauge |
| dynamo_failure_detection_duration_seconds | Histogram |
| dynamo_anti_entropy_repairs_total | Counter |
| dynamo_disk_usage_bytes | Gauge |
| dynamo_executor_queue_size | Gauge |

Metrics will include appropriate labels such as node identifier, operation type, and operation outcome.

Individual keys, request identifiers, and customer identifiers must not be used as metric labels because they would create excessive metric cardinality.

Prometheus will evaluate alerting rules for:

- High request failure rates
- Excessive request latency
- Unavailable nodes
- Persistent quorum failures
- Growing hinted handoff queues
- Excessive disk usage
- Replication inconsistencies
- Missing telemetry

### 7.3 Grafana

Grafana will provide dashboards for viewing and analyzing system performance.

Dashboards will include:

**Cluster Overview**

- Total nodes
- Available nodes
- Unavailable nodes
- Overall throughput
- Read availability
- Write availability
- Request latency
- Active alerts

**Replication and Consistency**

- Replication success rate
- Quorum failures
- Version conflicts
- Pending hinted handoffs
- Anti-entropy repairs
- Estimated replica convergence

**Individual Node Performance**

- CPU utilization
- Memory utilization
- Disk usage
- Stored keys
- Request throughput
- Network traffic
- Executor queue sizes

**Failure and Recovery**

- Failure detection time
- Node recovery time
- Pending recovery operations
- Handoff completion rate
- Availability during node failures

### 7.4 Logs and Traces

Prometheus will store metrics but will not serve as the storage backend for logs and traces.

The system will additionally use:

- Grafana Loki for centralized log storage.
- Grafana Tempo for distributed trace storage.

Logs will include:

- Timestamp
- Node identifier
- Severity
- Request identifier
- Trace identifier
- Component name
- Event description

Sensitive application values and customer data will not be included in telemetry.

### 7.5 Observability Architecture

The telemetry pipeline will consist of the following:

- Dynamo nodes generate telemetry using OpenTelemetry.
- The OpenTelemetry Collector receives and processes telemetry.
- Prometheus collects metrics exposed by the collector.
- Loki receives and stores logs.
- Tempo receives and stores traces.
- Grafana queries all three data sources.

The observability infrastructure will operate independently from the core storage system.

Failure of Prometheus, Grafana, Loki, Tempo, or the OpenTelemetry Collector must not stop GET and PUT operations.

## 8. Control Console

The system will provide a web-based administrative control console.

The console will allow users to inspect, administer, and test the distributed system.

### 8.1 Monitoring Features

- Display the hash ring.
- Display physical and virtual nodes.
- Display node membership and health status.
- Display the preference list for a selected key.
- Display data distribution.
- Display stored versions of a selected test key.
- Display pending hinted handoffs.
- Display active recovery operations.
- Provide access to Grafana dashboards.

### 8.2 Administrative Features

- Start and stop nodes.
- Add and remove cluster members.
- Trigger anti-entropy synchronization.
- Trigger hinted handoff processing.
- Configure test workloads.
- Submit GET and PUT requests.
- Simulate network partitions.
- Simulate network latency.
- Restore network connectivity.
- Inspect replication status.

### 8.3 Fault Injection

The console will include a fault injection interface that allows failures to be simulated in a controlled environment.

Example demonstration:

1. Generate continuous GET and PUT requests.
2. Stop Node 3.
3. Observe changes in node availability.
4. Verify that client writes continue.
5. Observe hinted handoff records accumulating.
6. Restart Node 3.
7. Observe hinted handoffs being delivered.
8. Verify that the intended replicas converge.

Fault injection will be implemented through a separate management service that controls the local Docker deployment.

This service will not participate in the normal read or write request path.

### 8.4 Security

The administrative interface must require authentication.

Destructive operations must require explicit confirmation.

Administrative actions must be recorded in an audit log.

Fault injection functionality must be restricted to the experimental environment.

Failure of the control console must not affect the availability of the storage cluster.

## 9. Failure Scenarios and Design Limitations

### 9.1 Individual Node Failure

Problem: A node becomes unavailable while processing client requests.

Mitigation:

- Replication
- Sloppy quorums
- Hinted handoff
- Client retries through other nodes

### 9.2 Multiple Node Failures

Problem: Several replicas become unavailable simultaneously.

Mitigation:

- Extended preference lists
- Temporary replica substitution
- Configurable quorum requirements

Limitation: Requests must fail or return an unknown outcome if the required quorum cannot be satisfied.

### 9.3 Network Partition

Problem: Different groups of nodes cannot communicate with each other.

Mitigation:

- Allow independent processing where configured quorums can be reached.
- Preserve conflicting versions using vector clocks.
- Reconcile replicas after connectivity is restored.

Limitation: Some partitions may not contain enough reachable nodes to satisfy the configured quorum.

### 9.4 Concurrent Writes

Problem: Multiple clients modify the same key simultaneously.

Mitigation:

- Vector clocks
- Preservation of concurrent versions
- Application-level conflict resolution

Limitation: The system cannot automatically determine the correct semantic resolution for arbitrary values.

### 9.5 Coordinator Failure

Problem: A coordinator crashes before returning a response.

Mitigation:

- Retry requests through another node.
- Use persistent request identifiers.
- Preserve partially replicated versions.

Limitation: The client may not know whether a timed-out write was applied.

### 9.6 Permanent Data Loss

Problem: A node's persistent storage is destroyed.

Mitigation:

- Restore data from remaining replicas.
- Use anti-entropy to rebuild missing versions.

Limitation: Data cannot be recovered if every copy of an acknowledged version has been destroyed.

### 9.7 Membership Inconsistency

Problem: Nodes temporarily disagree about cluster membership or key ownership.

Mitigation:

- Version membership information.
- Gossip membership updates.
- Preserve data during ownership transitions.
- Avoid concurrent administrative membership changes.

### 9.8 Uneven Data Distribution

Problem: Some nodes store significantly more data than others.

Mitigation:

- Consistent hashing
- Virtual nodes
- Monitoring per-node storage utilization
- Controlled rebalancing

### 9.9 Hot Keys

Problem: A frequently accessed key overloads its assigned replicas.

Mitigation:

- Concurrent request processing
- Bounded request queues
- Distribute reads among eligible replicas
- Monitor per-node request rates

Limitation: Consistent hashing alone cannot eliminate hot keys.

### 9.10 Resource Exhaustion

Problem: Excessive traffic consumes available threads, memory, disk space, or network capacity.

Mitigation:

- Bounded executors
- Backpressure
- Request deadlines
- Storage compaction
- Resource monitoring

### 9.11 Observability Failure

Problem: The telemetry collector or monitoring system becomes unavailable.

Mitigation:

- Asynchronous telemetry exporting
- Bounded telemetry buffers
- Independent storage operation
- Local diagnostic logging

### 9.12 Recovery Overload

Problem: A recovered node receives excessive hinted handoff and anti-entropy traffic.

Mitigation:

- Rate-limit recovery operations.
- Prioritize client requests.
- Use exponential backoff.
- Limit concurrent synchronization operations.

### 9.13 Clock Differences

Problem: Physical clocks differ between nodes.

Mitigation:

- Use vector clocks for causal ordering.
- Use monotonic clocks for local timeout measurements.
- Do not rely on wall-clock timestamps for conflict resolution.

### 9.14 Correlated Failures

Problem: Multiple node processes fail because they share the same physical machine or infrastructure.

Mitigation:

- Deploy replicas across independent failure domains in a production environment.

Limitation: Running five Docker containers on one computer demonstrates process-level fault tolerance but does not provide protection against physical machine failure.

### 9.15 Design Trade-offs

The system prioritizes:

- Availability over strong consistency.
- Decentralization over centralized coordination.
- Asynchronous recovery over blocking client requests.
- Data preservation over automatic conflict elimination.

The system does not guarantee:

- Absolute availability
- Linearizability
- Immediate replica consistency
- Multi-key transactions
- Exactly-once request execution
- Protection against the simultaneous destruction of every replica
- Automatic semantic resolution of arbitrary conflicting values

## 10. Testing Strategy

Testing will evaluate functional correctness, performance, concurrency, consistency, durability, and fault tolerance.

### 10.1 Unit Testing

JUnit tests will validate individual components.

Tests will include:

- Consistent hash ring construction
- Preference list generation
- Virtual node distribution
- Distinct physical replica selection
- Vector clock comparisons
- Concurrent version detection
- Quorum calculations
- Storage operations
- Write-ahead log recovery
- Membership version comparisons
- Hinted handoff metadata
- Merkle tree construction and comparison
- Request timeout behavior

### 10.2 Integration Testing

Integration tests will validate communication between components and nodes.

Tests will include:

- Writing a value to the cluster
- Reading a previously written value
- Replicating values across multiple nodes
- Preserving concurrent versions
- Adding and removing nodes
- Recovering persisted values after restart
- Propagating membership changes
- Transferring hinted replicas
- Repairing inconsistent replicas

### 10.3 Fault Tolerance Testing

| Test | Expected Result |
|---|---|
| Stop one node | Reads and writes continue |
| Stop two nodes | Operations continue when sloppy quorums remain achievable |
| Stop all but one node with W = 2 | Writes do not return false success |
| Stop all but one node with W = 1 | Writes succeed if the remaining node can persist data |
| Restart a failed node | Persisted data is recovered |
| Partition the network | Reachable groups process operations when quorum requirements are satisfied |
| Restore the network | Replicas eventually converge |
| Crash a coordinator during a write | Client can retry through another node |
| Crash a hinted handoff node | Hints survive restart or remaining copies support recovery |
| Disable monitoring infrastructure | Storage operations continue |
| Exhaust a node's disk space | Failed writes are not acknowledged |

### 10.4 Concurrency Testing

Concurrency tests will simulate multiple clients simultaneously accessing the cluster.

Scenarios:

- Multiple clients reading the same key
- Multiple clients writing the same key
- Multiple clients writing different keys
- Concurrent reads and writes
- Replica recovery during active requests
- Membership changes during active requests
- Duplicate requests and retries
- Simultaneous anti-entropy and storage updates

Tests will verify that there are no deadlocks, unintended version losses, corrupted records, or incorrect quorum acknowledgements.

### 10.5 Performance Testing

A workload generator will produce configurable GET and PUT traffic.

Measurements will include:

- Requests per second
- Average latency
- p50 latency
- p95 latency
- p99 latency
- Error rate
- CPU utilization
- Memory utilization
- Disk utilization
- Network utilization

The system will be evaluated under increasing workloads until its performance limits are identified.

Different N, R, and W configurations will be compared to understand their impact on performance, durability, consistency, and availability.

### 10.6 Consistency Testing

Consistency tests will intentionally create divergent replicas.

The tests will verify that:

- Causally obsolete versions are removed.
- Concurrent versions are preserved.
- Read repair transfers missing versions.
- Hinted handoff restores temporary replicas.
- Anti-entropy restores permanently inconsistent replicas.
- Replicas converge once communication is restored and writes stop.
- Previously acknowledged data is not unintentionally lost.

### 10.7 Observability Testing

Tests will verify that:

- Every component generates appropriate metrics.
- Prometheus successfully collects metrics.
- Grafana dashboards display accurate information.
- Failed nodes are visible in monitoring dashboards.
- Request traces propagate across nodes.
- Alerts activate when configured thresholds are exceeded.
- Monitoring failures do not affect storage availability.

### 10.8 Final Acceptance Criteria

The implementation will be considered complete when:

- All major system components are implemented.
- Unit and integration tests pass.
- The system supports concurrent GET and PUT operations.
- Client requests continue during individual node failures.
- Acknowledged writes survive individual node crashes under the default configuration.
- Conflicting versions are correctly identified and preserved.
- Failed nodes automatically recover missing replicas.
- Membership changes do not require a full cluster shutdown.
- The system provides functioning observability dashboards.
- The control console supports monitoring and fault injection.
- Defined SLIs can be measured.
- Performance results are compared against the defined SLOs.
- Known limitations and failed SLOs are documented.
