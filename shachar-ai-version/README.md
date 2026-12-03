# Dynamo classroom prototype

A leaderless, disk-backed key-value store with five independent Go nodes, an authenticated experiment console, and a Prometheus, Grafana, OpenTelemetry, and Tempo stack.

## Start the full demo

Run these from `shachar-ai-version/` with Docker Compose and Python 3.

```sh
docker compose up --build -d
python3 console/server.py --mode compose
```

| Service | Local address |
| --- | --- |
| Control console | [localhost:8190](http://localhost:8190/) with token `local-demo-token` |
| Dynamo nodes | `127.0.0.1:8181` through `127.0.0.1:8185` |
| Grafana | [Dynamo cluster dashboard](http://localhost:3100/d/dynamo-cluster) with Grafana's initial `admin/admin` login |
| Prometheus | [Scrape targets](http://localhost:9190/targets) |

Set `ADMIN_TOKEN` in both shells to use a different demo token. `docker compose down` stops the deployment and keeps the stored data. Compose and the local launcher use the same node ports by default, so use one at a time or set `DYNAMO_LOCAL_BASE_PORT` for all native commands.

## Try a request

```sh
curl -sS -X PUT http://127.0.0.1:8181/kv/cart --data-binary 'apple'
curl -sS http://127.0.0.1:8182/kv/cart
```

Writes take raw bytes up to 4 KiB. Reads return Base64-encoded versions, their vector clocks, and an opaque `context`. To replace a causally observed value or resolve siblings, send the returned context back in `X-Dynamo-Context`.

```sh
context=$(curl -fsS http://127.0.0.1:8182/kv/cart |
  python3 -c 'import json,sys; print(json.load(sys.stdin)["context"])')
curl -sS -X PUT http://127.0.0.1:8183/kv/cart \
  -H "X-Dynamo-Context: $context" --data-binary 'apple,pear'
```

A write response lists the nodes that durably acknowledged it. A `503` with `outcome: unknown` means some replicas may have committed the write. A `404` means the read quorum found no visible version.

## Try failures in the console

1. Enter a key and select **Inspect replicas** to see its owners. Stop an owner, choose another node, and PUT a value. Inspect again to see which fallback is holding a hint.
2. Start the stopped node and watch the hint disappear after durable delivery. The target's local version becomes visible in **Inspect replicas**.
3. For a partition, choose a group of two nodes and block every member of the other group from each of those two nodes. Write different values for a fresh key through a node on each side, leaving causal context blank for both writes. Heal the two nodes. GET the sibling versions and use the returned context to PUT a merged value.
4. Select the spare `n6` and start its process. Select an active node, choose `n6` under **Membership**, and add it. Watch the new epoch and token assignments propagate. Membership edits should be made through one active node and completed one at a time.
5. Use **Workload** to generate requests while watching rates, latency, peer reachability, hints, and recovery in Grafana. Open **Explore → Tempo** to inspect sampled request and replica spans.

To experiment with one durable acknowledgment, start all Compose nodes with `W=1 docker compose up -d --force-recreate`. Use the same quorum settings across the cluster.

## Run without Docker

Requires Go 1.23+, Python 3 and macOS or Linux. Prometheus-format metrics remain available at each node's `/metrics`.

```sh
go build -o bin/dynamo ./cmd/dynamo
python3 console/cluster.py start
python3 console/server.py
```

Stop the local nodes with `python3 console/cluster.py stop`. They keep running if you close the console. Local data and JSON logs live in `.local/native-8180/`.

## Verify and measure

```sh
go test -race ./...
python3 tests/smoke.py
python3 console/benchmark.py --seconds 600 --warmup 10 --keys 256 --size 4096
```

The smoke test starts six isolated processes on ephemeral ports and uses temporary storage. The benchmark targets whichever five-node demo is running and adds its own test keys. See [design.md](design.md) for the architecture, consistency semantics, SLOs, and measured results. [spec.md](spec.md) maps requirements to the implementation and checks.
