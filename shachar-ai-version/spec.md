# Dynamo prototype specification

## Principles

An acknowledgment means the configured number of independent processes committed to disk. A network timeout may have an unknown result. Every active member can coordinate. Client context resolves conflicts. Monitoring and experiment controls stay outside the client request path.

## Scenarios and acceptance

| ID | Scenario | Observable result |
| --- | --- | --- |
| A | Write arbitrary bytes at one node and read at another | Identical bytes, a version, and reusable causal context |
| B | Stop an intended replica during a write | Two durable acknowledgments when reachable, a persisted fallback hint, and automatic delivery after the target returns |
| C | Isolate two groups and write through each | The winning partitions meet their configured quorums independently. After healing, concurrent values are visible and a context-bearing write resolves them |
| D | Reach fewer peers than configured | A deadline-bounded 503. A PUT reports an unknown outcome |
| E | Restore an old or empty replica | Periodic digest comparison restores values without a foreground read |
| F | Start a new member and change membership | The change propagates and its intended keys migrate while the cluster remains online |
| G | Observe and operate an experiment | A local authenticated console, metrics and traces, failure controls, and a runnable load generator |

## Implementation sequence

- [x] Establish the ring, causal model and transactional storage. Verify ring uniqueness, siblings and disk reopen.
- [x] Wire the peer and client APIs, then test binary values, quorum counting and deadlines.
- [x] Add gossip, handoff and digest repair, then exercise process crashes, partitions, recovery and topology changes.
- [x] Add the console, metrics and traces. Start the deployment and verify the dashboard and an end-to-end trace.
- [x] Compare the reference load run with the targets in `design.md` and record measurement limits.

The principles, scenarios, plan and verification follow the [Spec Kit Quickstart](https://github.github.com/spec-kit/quickstart.html). The prototype is inspired by the [Dynamo paper](https://www.amazon.science/publications/dynamo-amazons-highly-available-key-value-store).
