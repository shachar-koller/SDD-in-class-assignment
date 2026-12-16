# Amazon Dynamo Implementation

## 0. api for us to access the database
- user can submit Get and Put requests
- we have a CartRepresentation, and ItemForSale class
- CartRepresentation stores a list of ItemForSales
- all gets and puts are just new CartRepresentation, the client handles adding / removing things from the list and stuff
- so if the user puts something in the cart, the client before sending to the db, will get the latest CartRepresentation, add the item to it's list, and then send back to the db a new CartRepresentation
- and when reconciliation time comes, it'll be done through these objects

## 1. System Overview
- Our system will be an implementation of Amazon Dynamo, a decentralized, highly available, distributed key-value storage system.
- The primary objective is to maximize availability, particularly for write operations, while maintaining durability and eventual consistency across multiple nodes.
- The system is designed around the example of an e-commerce shopping cart. Customers should be able to add items to their shopping carts even when individual servers fail, network partitions occur, or replicas temporarily contain inconsistent data.
- Rather than requiring immediate consistency across every replica, the system will allow temporary inconsistencies and reconcile them over time.
- there should be a dashboard to monitor things
- and a testing site with a fake amazon page that allows you to see what happens in different failure scenarios

## 2. Functional Requirements
- always available to write always always always

## 3. High-Level Architecture
- we want three ways for the user to be able to configure things:
  - a webapp dashboard
  - a cli
  - and an api
- technical stuff:
  - java 21
  - maven
  - for demo, 5 nodes, running on docker
  - 128 virtual tokens per each node
  - persistent local storage
  - testing using Junit
  - monitoring using OpenTelemetry, Prometheus, Grafana
- CLIENTS CAN CONNECT TO ANY NODE, AND THE RECIEVING NODE WILL FORWARD THE REQUESTS TO THE "CORRECT" NODE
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


## 4. System Components
- load balancer / node that chooses what node to send the items to (request coordinator)
- nodes that sit in a ring
- tokens
- token distribution

### 4.1 Request Coordinator
- when user submits a request, it goes straight to the reqcoordinator
- the reccoordinator has a strategy to figure out which node to send it to:
  - usually, the node that just fits the normal strategy, so if the key belongs to the part of the circle where that node sits
  - but sometimes that node won't be avaialble, so the reqcoordinator will need to have backup strategies
  - each request is given an ID, and the id maps to a certain node on the ring


### 4.2 Partitioning
- because all the nodes sit on a ring, so if one goes down, its not a problem because the ring has an order to it
- so basically a node can just pass the message to the next node, even if the ideal node is missing


### 4.3 Persistent Storage
- so each node contains it's own local persistent storage
- it's basically just a k:v pair
- each record (CartRepresentation object) contains:
  - key
  - value
  - vector clock
  - request ID
  - timestamp (? isn't that just a vector clock)
  - optional hinted handoff metadata
  - a key might store multiple concurrent versions! 


### 4.4 Replication
- each key will be replicated on N physical nodes
- user can change the N value in the dashboard
- intiially n = 3

### 4.5 Quorum Management
- quorum management is how many replica responsess are needed before it can be considered successful
- N = intended replicas
- R = minimum reads for success
- W = minimum writes for success
- user can set these in the dashboard / cli too 
- follow the best practice R+W >N, but in theory user can set whatever they want, bc they might have different prioritues

### 4.6 Versioning
- use vector clocks to represent causal relationships between versions of a value
- this is dif from the timestamps which can't be trusted for this type of thing, but can be useful for monitoring and stuff 

### 4.7 Membership and Gossip
- gossip protocal to determine membership
- membership table with data
- at a user-configurable interval, each node will select another node and gossip with each other

### 4.8 Failure Detection
- every node indepentalydly montiros reachablility of other nodes
- periodic configurable heartbeat or ping message
- node health states:
  - ALIVE
  - SUSPECT
  - UNREACHABLE
  - RECOVERABLE
- the above are determined by latency how long the response takes


### 4.9 Hinted Handoff
- temprory solution while ideal node replica is unavailable
- if write can't reach ideal node, coordinator selects a substitiurte
- substtite stores the value with a hint iding the intended node
- after a exponential backoff retries to ideal node

### 4.10 Anti-Entropy
- 

### 4.11 network comms
- 

### 4.12 concurrency and resource manangmenet 
- 

## 5. Request Lifecycles
PUT: 
GET:
FAILURE:
RECOVERY:

## 6. SLIs and SLOs
| SLI | SLO |
|---|---|
| write availability | 99.99% |
| read availability | 99.99% |
| get latency | p95 under 50ms |
| put latency | p95 under 100ms |
| request completion latency | p99 under 250ms |
| throughput | 1000 req/sec | 
| single node failure | continues serving both reads and writes | 
| eventual convergence | within 60 seconds after a recovery | 
| user "add to cart" actions | 99.999999% success |

## 7. Observability
- use opentelemetry, prometheus, and grafana
- there should be a second tab in our dashboard for these analytics, seperate from the visual dynamo ring


## 8. Control Console
- browser UI, can be run locally or can be hosted (ours will be hosted on github pages)
- can log in with username and password
- can view the hashring, per node health, stored-key and hint counts, memberships, partitiions, logs audit actions
- simple clean dashboard to monitor health


## 9. Failure Scenarios and Design Limitations
- all possible failure scenarios should be considered
- Node loss, Partitioning, Crashes, Recovery limitations, Membership control, Storage

## 10. Testing Strategy
- run Junit test on each part of the system
- run clean test
- run with tests with semantic and with syntactic reconcilliation
- kill nodes arbitrailriy, 1 at a time
- kill node arbitrarily, multiple at a time
- split the ring into to partitions and check behavior on both indeividualy
- corrupt data and see what happens