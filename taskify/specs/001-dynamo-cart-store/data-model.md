# Data Model: Dynamo-Style Shopping Cart Store

Reasons for these choices are in [research.md](./research.md).

## Cart application

The store sees a cart only as opaque bytes. The Java and JavaScript clients must use exactly this format.

- **Key**: `cart:<shopper>`, where `<shopper>` is 1 to 64 letters, digits, `-` or `_`
- **Value**: UTF-8 JSON, for example
  `{"items": [{"id": "book", "name": "Book", "priceCents": 1299, "quantity": 1}]}`

### CartRepresentation

- `items`: list of `ItemForSale`, unique by `id`

**Merge**: union by item `id`, keeping the larger quantity. If name or price differ, keep the values that sort
first, so every client gets the same result. Removed items may reappear.

### ItemForSale

- `id`: non-empty text
- `name`: non-empty text
- `priceCents`: whole number, 0 or more
- `quantity`: whole number, 1 or more (removing the last one removes the item)

## Stored data

### Version

- `value`: bytes, up to 1 MB (performance targets assume up to 4 KB)
- `context`: `VectorClock` of what the writer had seen
- `dot`: `(actor, counter)` that created this version
- `requestId`: UUID
- `timestamp`: wall-clock time, for display only
- `checksum`: CRC32 of `value`

**Obsolete rule**: X is obsolete if some version Y has `Y.context[X.dot.actor] >= X.dot.counter`.
Versions that do not make each other obsolete are siblings.

### VectorClock

- `entries`: map of actor to `(counter, lastUpdated)`; the oldest is dropped above the limit (default 10)
- `actor`: `<nodeId>:<storageId>`, or a one-off name in the cases listed in research R4

The context returned by a get merges the contexts and dots of all returned versions. Clients treat it as opaque.

### KeyRecord

- `key`: text, 1 to 256 characters
- `versions`: current versions only
- `recentRequestIds`: last 20 applied

### Hint

- `targetNode`, `key`, `versions`
- `attempts`, `nextAttemptAt`

Created on a substitute, deleted after the target confirms it has saved the data. Survives restarts.

## Cluster data

### Member

- `nodeId`: matches `node[0-9]+`
- `address`: host and port
- `virtualNodes`: default 128
- `status`: see below
- `incarnation`, `version`: the higher pair wins when gossip entries differ

```text
JOINING -> ACTIVE -> LEAVING -> REMOVED
              \___________________^   (dead node removed by the operator)
```

A removed node may return only with a higher incarnation and an empty disk.

### PeerHealth

Local to each node; never changes membership or key ownership.

```text
ALIVE -> SUSPECT -> UNREACHABLE -> RECOVERING -> ALIVE
  ^_________/            ^______________/
```

- `state`, `lastContact`, `missedInARow`, `lastLatencyMs`

### ClusterConfig

| Field | Default | Rule |
|---|---|---|
| `n`, `r`, `w` | 3, 2, 2 | `1 <= r,w <= n <= active nodes`; warn if `r + w <= n` |
| `gossipIntervalMs` | 1000 | 100 or more |
| `heartbeatIntervalMs` | 1000 | 100 or more |
| `suspectAfterMisses` | 3 | 1 or more |
| `unreachableAfterMs` | 5000 | longer than the heartbeat interval |
| `slowReplyMs` | 500 | 1 or more |
| `recoverAfterReplies` | 3 | 1 or more |
| `replicaTimeoutMs` | 300 | less than `requestTimeoutMs` |
| `requestTimeoutMs` | 1000 | 1 or more |
| `antiEntropyIntervalMs` | 5000 | 1000 or more |
| `clockLimit` | 10 | 2 or more |
| `version`, `updatedBy` | | higher version wins; ties go to the higher node ID |

`virtualNodes` is set when a node first starts, not while it is running. The client's overall limit
(default 3 s) is a client setting.

### AuditEntry

- `time`, `user`, `action`, `parameters`, `result`, `recordedBy`

Appended to a file by the process that received the action. The console combines entries from all processes.

### FaultState

- `blockedPeers`: node IDs whose internal traffic is refused; empty after healing or restart
