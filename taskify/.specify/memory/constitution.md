<!--
Sync Impact Report
- Version change: (unfilled template) → 1.0.0
- Modified principles (template placeholders → named principles):
  - [PRINCIPLE_1_NAME] → I. Faithful to the Dynamo Paper
  - [PRINCIPLE_2_NAME] → II. Always Writeable (Availability First)
  - [PRINCIPLE_3_NAME] → III. Educational Simplicity (No Over-Engineering)
  - [PRINCIPLE_4_NAME] → IV. Demonstrable Correctness Under Failure
  - [PRINCIPLE_5_NAME] → V. The Team Design Document Is the Source of Truth
- Added sections: Scope & Constraints; Development Workflow & Quality Gates; Governance
- Removed sections: none
- Templates: none modified (dependent templates read the constitution at runtime)
- Follow-up TODOs:
  - The team's detailed design markdown has not been added to this project yet; once it is,
    reference its path in Principle V.
  - Technology stack is intentionally not fixed here; it is decided in the plan from the
    team's design document.
-->

# Dynamo Replica Constitution

## Core Principles

### I. Faithful to the Dynamo Paper

The system is an educational replica of Amazon Dynamo as described in the paper
"Dynamo: Amazon's Highly Available Key-value Store" (DeCandia et al., SOSP 2007).
Every feature MUST map to a mechanism in that paper, and the following core techniques
MUST be implemented in recognizable form:

- Partitioning via consistent hashing on a ring with virtual nodes (tokens).
- Replication of each key to N nodes along the ring (the preference list).
- Configurable sloppy quorum with parameters N, R, W (default N=3, R=2, W=2).
- Versioning with vector clocks; concurrent (sibling) versions are kept and returned to
  the client for reconciliation rather than silently discarded.
- Hinted handoff for writes destined to unavailable nodes.
- Read repair, and anti-entropy replica synchronization using Merkle trees.
- Decentralized, gossip-based membership and failure detection; no permanent leader and
  no single point of failure.
- A simple `get(key)` / `put(key, context, object)` key-value interface.

Any deliberate deviation from the paper MUST be written down (what, why, and what the paper
does instead) in the design/plan documents.

**Rationale**: The project is graded on how well it follows the Dynamo paper. Named,
traceable mechanisms make the work easy to explain and easy to grade.

### II. Always Writeable (Availability First)

A `put` MUST succeed as long as at least W reachable nodes (including stand-ins via sloppy
quorum) can accept it, even during node failures or network partitions. The system MUST
prefer accepting a write and reconciling later over rejecting it. Any node MUST be able to
accept a client request and coordinate or forward it. Strong consistency and ACID
transactions are explicitly out of scope; eventual consistency is the target.

**Rationale**: "Always writeable" is Dynamo's central design goal (the shopping-cart
example). The system is judged first on availability.

### III. Educational Simplicity (No Over-Engineering)

The code MUST be readable by a classmate in one sitting per component. Concretely:

- Prefer the simplest implementation that demonstrates the mechanism (e.g. in-process or
  file-based storage over a production storage engine; plain HTTP/JSON over custom
  binary protocols).
- No abstractions, frameworks, plugin systems, or configuration layers that the paper's
  mechanisms do not need. Add a dependency only when it clearly saves effort.
- Production concerns (security/auth, multi-datacenter deployment, autoscaling,
  performance tuning beyond "works for a demo") are out of scope unless the design
  document requires them.
- Each core mechanism SHOULD live in its own clearly named module with a short comment
  pointing to the relevant paper section.

**Rationale**: The goal is learning and demonstrating distributed-systems ideas, not
building a production database. Over-engineering costs time and hides the ideas.

### IV. Demonstrable Correctness Under Failure

Each core mechanism from Principle I MUST have at least one automated test, and the
system MUST be demonstrable running as a multi-node cluster (at least 5 nodes for the
demo). The following scenarios MUST be reproducible on demand (scripted or via a UI):

- Normal reads and writes with quorum.
- A node crash during writes, showing hinted handoff and later delivery.
- A network partition producing concurrent versions, showing vector-clock siblings and
  client reconciliation.
- A node rejoining and catching up through read repair / anti-entropy.
- Adding or removing a node and the resulting key redistribution.

Node state (ring membership, replicas held, pending hints, versions per key) MUST be
observable through logs or a simple status endpoint/dashboard.

**Rationale**: A demo that visibly survives failures is the strongest evidence that the
system works and is what earns the grade.

### V. The Team Design Document Is the Source of Truth

The team's detailed design markdown (to be added to this project) defines the concrete
scope, terminology, tech stack and demo plan. Specs, plans and tasks MUST align with it.
Where the design document and the Dynamo paper conflict, the design document wins for
scope, and the deviation MUST be recorded per Principle I. Where the design document is
silent, follow the paper, then Principle III.

**Rationale**: The team, not the tooling, owns the design decisions.

## Scope & Constraints

- **Data model**: Opaque values addressed by a key (e.g. a shopping-cart object). No
  secondary indexes, range queries, or query language.
- **Deployment**: Runs locally (e.g. via containers or multiple processes on one machine).
  Real multi-region deployment is out of scope.
- **Persistence**: Each node keeps its own local durable storage so data survives a node
  restart.
- **Configuration**: N, R, W, number of virtual nodes per node, and cluster membership
  MUST be configurable without code changes.
- **Tech stack**: Chosen in the implementation plan, following the team design document;
  it is not fixed by this constitution.

## Development Workflow & Quality Gates

- Work follows the Spec Kit flow: specify → (clarify) → plan → tasks → implement.
- Every plan MUST include a "Constitution Check" confirming Principles I–V, listing any
  paper deviations and justifying any added complexity.
- A feature is done only when its tests pass and its failure scenario (if any) can be
  demonstrated.
- The project MUST include a README that explains how to run the cluster, how to run the
  tests and the demo scenarios, and which paper section each component implements.
- Commits SHOULD be small and descriptive so the team's process is visible to graders.

## Governance

This constitution supersedes other practices for this project. Amendments are made by
updating this file (via `/speckit-constitution`) with team agreement and a version bump:

- MAJOR: removing or redefining a principle.
- MINOR: adding a principle or section, or materially expanding guidance.
- PATCH: wording and clarification fixes.

Every spec, plan, and task list MUST be checked against these principles; violations are
either fixed or explicitly justified in the plan's complexity/deviation notes.

**Version**: 1.0.0 | **Ratified**: 2026-12-15 | **Last Amended**: 2026-12-15
