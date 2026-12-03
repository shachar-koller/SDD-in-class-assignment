# Amazon Dynamo — COM3800 SDD prototype

A Java 21 decentralized key-value store inspired by the original Dynamo paper, with five independently persistent node processes. This is a coursework prototype, not a production database or a complete reproduction of Dynamo.

## Run locally on your Mac

Install Java 21, Maven and Docker Desktop. Python 3 is needed for the console and smoke test. Run these commands from this SDD directory:

```bash
mvn test
python3 scripts/smoke.py
docker compose up --build -d
python3 scripts/console.py
```

Open http://localhost:8090 and enter the demo admin token `local-demo-token` (or your own ADMIN_TOKEN exported in both shells). Grafana: http://localhost:3000 (initial default admin/admin, change when prompted). Prometheus: http://localhost:9090. Nodes: localhost ports 8081–8085. The Docker build downloads Maven dependencies and the OpenTelemetry Java agent. `docker compose down` stops the cluster and retains data. `docker compose down -v` destroys stored data; use only for a deliberate reset.

## API example

```bash
curl -s -X PUT http://localhost:8081/kv/cart -d 'apple'
curl -s http://localhost:8082/kv/cart
```

GET returns a JSON object with `versions` and a merged `context` string. To update after a read, copy that context into the `X-Context` header:

```bash
curl -s -X PUT http://localhost:8083/kv/cart -H 'X-Context: n1:1' -d 'apple,pear'
```

The context above is only an example; use the actual returned value. Blind writes on different coordinators can produce siblings; applications must reconcile them. The server accepts UTF-8 values up to 4 KiB, not a shopping-cart-specific schema. Optional `X-Request-Id` is recorded but does not provide cross-node exactly-once deduplication. 503 on PUT means outcome unknown, not guaranteed rollback. GET 404 means the read quorum returned no visible version, not global proof of absence.

## Failure demo

1. PUT a key, GET it through a different node. Inspect its preference list in the console.
2. Stop a preferred node using the console or `docker compose stop n3` (substitute the actual preferred node).
3. Send another write with the previous causal context. Inspect pending hints.
4. Restart the node with `docker compose start n3`. Observe hints drain and replicas converge.
5. Stop four nodes. With default W=2, writes should return 503.
6. Start them again. Test eventual recovery. Change W explicitly in `.env` and recreate all nodes if you want a W=1 experiment. Never silently lower the quorum.

The console also supports blocking selected peer IDs (comma separated), healing, repair, handoff, preference lists, and a small load test. Partition rules affect both incoming and outgoing internal RPCs for the selected peer on that node. For a two-group partition, configure all cross-group peers on each side. This is application-level fault injection, not OS network isolation.

## Project layout

- `src/main/java/dynamo/Node.java`: HTTP API, coordination, quorum, gossip, failure observations, repair, admin endpoints.
- `Model.java`: vector clocks, ring, membership and wire records.
- `Store.java`: synchronized durable append-only WAL, replay, hints, compaction.
- `Metrics.java`: Prometheus-format counters and latency histogram.
- `src/test`: JUnit tests; `scripts/smoke.py`: real multi-process integration checks using only JDK and Python.
- `compose.yml`, `Dockerfile`, `observability/`: deployment and dashboards.
- `scripts/console.py`: local authenticated browser console.
- `DESIGN.md`, `SPEC.md`, `PLAN.md`, `TASKS.md`: design and implementation tracking; read the limitations before submitting.

## Known limitations and verification

See TEST-RESULTS.md and DESIGN.md. The prototype uses a shared demo token and filtered Java serialization on internal RPCs, plain HTTP, local volumes, and an all-to-all gossip sweep. Do not expose it to the internet. No distributed exactly-once semantics, TLS, dynamic deployment orchestration, production membership consensus, bounded WAL disk guarantee, or formal proof of durability. Counter and membership atomic rename are not directory-fsynced; host power-loss durability is not established. Membership updates must be serialized by the operator. Old copies are deliberately retained after topology changes. Metrics and traces are not complete for every component; Docker/Grafana/OTel configuration has not been executed in the build environment. No SLO is claimed achieved without a benchmark.
