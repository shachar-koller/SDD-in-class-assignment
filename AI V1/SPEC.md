# Functional specification

- FR-001 Any active node accepts GET/PUT; client values are UTF-8 ≤4096 bytes.
- FR-002 Ring returns distinct physical members in deterministic order.
- FR-003 PUT success requires W distinct durable acknowledgments; deadline failure is reported as unknown outcome.
- FR-004 GET requires R valid responses, returns maximal causal versions and merged context.
- FR-005 Replicas persist before acknowledging; incomplete WAL tail is discarded at restart.
- FR-006 Substitute replicas persist hints and deliver them after recovery.
- FR-007 Periodic Merkle comparison and read repair reconcile replicas.
- FR-008 Gossip propagates operator-serialized membership; reachability is local.
- FR-009 Monitoring exposes metrics without becoming a data-path dependency.
- FR-010 Local authenticated console inspects and injects controlled failures.

Acceptance: run smoke test and Maven tests; validate Docker services and benchmarks before marking full acceptance. See DESIGN.md for trade-offs.
