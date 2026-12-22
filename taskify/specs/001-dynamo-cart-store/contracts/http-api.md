# HTTP API Contract

JSON over HTTP. Nodes listen on host ports 8081 to 8088 and the control service on 8090.

| Path | Access |
|---|---|
| `/kv/*`, `/health`, `/client-outcomes` | Open |
| `/admin/*`, `/control/*` | Operator login (HTTP Basic) |
| `/internal/*` | Cluster secret, nodes only |

Errors look like `{"error": "<code>", "message": "<plain explanation>"}`.
Browser access is limited to configured page origins.

## Data

### `GET /kv/{key}`

`200`:

```json
{
  "versions": [{"value": "<base64>", "clock": {"node1:ab12": 4}, "timestamp": "..."}],
  "context": "<opaque>",
  "servedBy": {"receivedBy": "node4", "coordinator": "node1", "replicas": ["node1", "node2"]}
}
```

More than one entry in `versions` means siblings.

- `404 not_found`: R replicas answered and none has the key
- `503 insufficient_replicas`: includes `responded`, `required`, and any `versions` and `context` found

### `PUT /kv/{key}`

Headers: `X-Request-Id` (UUID, the same on every retry) and `X-Attempt` (starts at 1). A missing request ID is
generated, but such a request cannot be retried safely.

```json
{"value": "<base64>", "context": "<from the last get, or null>"}
```

- `200`: `{"context", "servedBy", "hintedFor": [{"target": "node2", "heldBy": "node5"}]}`
- `400 invalid_request`: bad key, value or context
- `503 insufficient_replicas`: confirmed failure, nothing was stored
- `504 outcome_unknown`: some replicas may have stored it; retry with the same request ID

### Client retries

On a connection error, `503` or `504`, try another node with the same request ID until the 3 s limit.

### `GET /health`

`200 {"nodeId": "node1", "status": "ACTIVE"}`

### `POST /client-outcomes`

List of `{"operation", "success", "attempts", "durationMs"}`. Used for metrics only. Returns `202`.

## Operator: any node

| Request | Result |
|---|---|
| `GET /admin/status` | Members, this node's health view, key and hint counts, differing key ranges, blocked peers, config |
| `GET /admin/ring` | Virtual positions and owners |
| `GET /admin/keys/{key}` | Preference list, plus versions and hints on this node |
| `GET /admin/logs` | Recent events on this node |
| `GET /admin/audit` | Audit entries recorded by this node |
| `PUT /admin/config` | `200 {"config", "warnings": []}`, or `400 invalid_config` |
| `POST /admin/members` | `{"nodeId", "address"}`; `202`, or `409 change_in_progress` |
| `DELETE /admin/members/{nodeId}` | `202`, or `409` if a change is running or fewer than N nodes would remain |
| `PUT /admin/faults/partition` | `{"blockedPeers": [...]}`; an empty list heals |
| `DELETE /admin/hints/{nodeId}` | Test aid: drops hints this node holds for that target |
| `POST /admin/faults/corrupt` | `{"key"}`; damages this node's copy |

## Operator: control service

It also serves the files in `web/` at `/`, without login, for local use.

| Request | Result |
|---|---|
| `GET /control/nodes` | Container state of each node |
| `POST /control/nodes/kill` | `{"nodeIds": [...]}`; kills one or several |
| `POST /control/nodes/{nodeId}/start` | Starts a killed node |
| `POST /control/nodes/add` | Starts the next spare and joins it to the cluster |
| `POST /control/partition` | `{"groups": [["node1","node2"], ["node3","node4","node5"]]}`; applies to all nodes |
| `POST /control/heal` | Clears the partition on all nodes |
| `GET /control/metrics` | Series for the metrics tab |
| `GET /control/audit` | Actions recorded by the control service |

A group with fewer than W nodes is allowed, but the response includes a warning that it cannot accept writes.
If only some nodes accept a partition or heal, the result is `207` and lists the nodes that failed.

## Between nodes

All are `POST`, carry the sender's node ID, and are refused when the sender is blocked.

| Path | Purpose |
|---|---|
| `/internal/forward` | Pass a client request to a coordinator |
| `/internal/read` | Read one replica's versions |
| `/internal/write` | Save versions, optionally with a hint target |
| `/internal/gossip` | Exchange members, config and health views |
| `/internal/heartbeat` | Check that a peer is alive |
| `/internal/merkle` | Compare tree hashes for shared ranges |
| `/internal/transfer` | Send key records during repair or handover |
