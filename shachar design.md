# Amazon Dynamo Implementation

## 1. System Overview
- our own impl of dynamo

## 2. Functional Requirements
- always available to write always always always

## 3. High-Level Architecture
- we need a database avail 24/7 for users to add to cart and never fail
- we have lots of servers running around the world, and lots of nodes on each server
- no matter what happens, there always needs to be a server that accepts the user request
  - even if it means some nodes go "out of date" and fall behind, nodes #1 priority should be always accepting a user request
- query model:
  - key:value store
  - all state in our system is stored as binary objects mapped to by a key
  - we don't need anything more complicated than that
- because we priotiize availability, we don't need to be fully ACID (Atomicity, Consistency, Isolation, Durability)
  - for example we don't really need to be strongly consistent. we're okay with nodes going out of date slightly if it means 100% availability
- no permanent leader, so that we don't have a single point of failure


- [ ]

```mermaid
graph TD
    C[Client] --> L[Leader]
    L --> F1[Follower 1]
    L --> F2[Follower 2]
    L --> F3[Follower 3]
```

<details>
<summary>What is a Raft election?</summary>

A process by which nodes elect a new leader.

</details>


> [!NOTE]
> Raft guarantees at most one leader per term.

> [!WARNING]
> A network partition can prevent consensus.

> [!TIP]
> Randomize election timeouts.

```java
public synchronized void electLeader() {
    currentTerm++;
    votedFor = serverId;
    requestVotes();
}
```

## 4. System Components
- 

### 4.1 Request Coordinator
### 4.2 Partitioning
### 4.3 Persistent Storage
### 4.4 Replication
### 4.5 Quorum Management
### 4.6 Versioning
### 4.7 Membership and Gossip
### 4.8 Failure Detection
### 4.9 Hinted Handoff
### 4.10 Anti-Entropy
## 5. Request Lifecycles
## 6. SLIs and SLOs
## 7. Observability
## 8. Control Console
## 9. Failure Scenarios and Design Limitations
## 10. Testing Strategy
