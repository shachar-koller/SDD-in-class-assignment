# CLI Contract

`./dynamo <command>` uses the same HTTP API as the console, so results are identical (FR-021).

Settings come from the environment: `DYNAMO_NODES` (default: local ports
8081 to 8085, or `NODE_PORT_PREFIX` followed by 1 to 5),
`DYNAMO_CONTROL` (default: local port 8090), `DYNAMO_USER`, `DYNAMO_PASSWORD` and
`DYNAMO_TIMEOUT_MS` (default 3000).

## Data and cart

```text
dynamo get <key>
dynamo put <key> <text> [--context <context>]
dynamo cart show <shopper>
dynamo cart add <shopper> <itemId> [--qty <n>]
dynamo cart remove <shopper> <itemId>
```

Cart commands merge siblings and write the result back, and say so when it happens.
`--node <nodeId>` makes that node the first one tried. `--only <nodeId>` uses no other node, like a
client that a partition has cut off from the rest.

## Operator

```text
dynamo status
dynamo ring
dynamo key <key>
dynamo logs [--node <nodeId>]
dynamo audit
dynamo config show
dynamo config set [--n <n>] [--r <r>] [--w <w>] [--gossip-ms <ms>] [--heartbeat-ms <ms>]
                  [--set <setting>=<value>]     # any other ClusterConfig setting
dynamo node add
dynamo node remove <nodeId>
dynamo node kill <nodeId>...
dynamo node start <nodeId>
dynamo partition <node,node> <node,node,node>
dynamo heal
dynamo corrupt <key> --node <nodeId>
dynamo hints clear <nodeId>          # on every reachable node
```

## Load test

```text
dynamo loadtest [--rps 1000] [--seconds 60] [--reads 80] [--value-bytes 4096] [--availability-only]
```

Requests during a 15-second warm-up at a rising rate are not measured. `--availability-only` checks success
rates but not speed; `scripts/rolling-kills.sh` uses it.

Prints success rates after retries, retry count, p50/p95/p99 latency, and pass or fail for each target.

## Output and exit codes

Output is readable text; `--json` prints the API response. Warnings and errors go to standard error.

| Code | Meaning |
|---|---|
| 0 | Success |
| 1 | Request failed |
| 2 | Wrong usage |
| 3 | Key not found |
| 4 | Write outcome unknown |
| 5 | Login rejected |
