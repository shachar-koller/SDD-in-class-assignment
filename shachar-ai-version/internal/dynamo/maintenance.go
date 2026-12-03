package dynamo

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"slices"
	"time"

	"go.opentelemetry.io/otel"
)

func (n *Node) Run(ctx context.Context) {
	// One worker per maintenance loop. Fault experiments can queue at most one
	// extra full sweep of each type.
	n.periodic(ctx, n.cfg.GossipPeriod, nil, func(ctx context.Context, _ bool) { n.gossip(ctx) })
	n.periodic(ctx, n.cfg.HandoffPeriod, n.handoffNow, n.handoff)
	n.periodic(ctx, n.cfg.RepairPeriod, n.repairNow, n.repairSweep)
	n.workers.Add(1)
	go func() {
		defer n.workers.Done()
		for {
			select {
			case <-ctx.Done():
				return
			case job := <-n.repairs:
				t := n.top.Load()
				if !slices.Contains(t.preference(job.key, n.cfg.Replicas), job.target) {
					continue
				}
				n.recover("read_repair", n.putReplica(ctx, t, job.target, replicaWrite{
					Key: job.key, Versions: job.versions,
				}))
			}
		}
	}()
}

func (n *Node) periodic(ctx context.Context, interval time.Duration, trigger <-chan struct{}, operation func(context.Context, bool)) {
	n.workers.Add(1)
	go func() {
		defer n.workers.Done()
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				operation(ctx, false)
			case <-trigger:
				operation(ctx, true)
			}
		}
	}()
}

func (n *Node) recover(kind string, err error) {
	if err != nil {
		n.metrics.recovery.WithLabelValues(kind, "error").Inc()
		return
	}
	n.metrics.recovery.WithLabelValues(kind, "ok").Inc()
}

func (n *Node) install(m Membership) error {
	n.member.Lock()
	defer n.member.Unlock()
	current := n.top.Load()
	if m.Epoch < current.Epoch {
		return nil
	}
	if m.Epoch == current.Epoch {
		if digest(m) != current.fingerprint {
			return errors.New("divergent membership at same epoch")
		}
		return nil
	}
	return n.installLocked(m)
}

func (n *Node) installLocked(m Membership) error {
	if err := validateMembership(m, n.cfg.Replicas); err != nil {
		return err
	}
	if err := n.store.saveMembership(m); err != nil {
		return err
	}
	n.top.Store(newTopology(m, n.cfg.VNodes))
	slog.Info("membership installed", "node", n.cfg.ID, "epoch", m.Epoch)
	return nil
}

func (n *Node) peerGossip(w http.ResponseWriter, r *http.Request) {
	var m Membership
	if !readJSON(w, r, &m, maxWire) {
		return
	}
	if err := n.install(m); err != nil {
		problem(w, http.StatusConflict, err.Error())
		return
	}
	respond(w, http.StatusOK, n.top.Load().Membership)
}

func (n *Node) gossip(ctx context.Context) {
	t := n.top.Load()
	for _, result := range fanout(n.peers(t, false), func(id string) (Membership, error) {
		var remote Membership
		err := n.rpc(ctx, id, t.Members[id].URL, http.MethodPost, "/peer/gossip", t.Membership, &remote)
		return remote, err
	}) {
		if result.err == nil {
			result.err = n.install(result.value)
		}
		n.observePeer(result.id, result.err)
	}
}

func (n *Node) peers(t *topology, activeOnly bool) []string {
	var ids []string
	for id, member := range t.Members {
		if id != n.cfg.ID && (!activeOnly || member.Active) {
			ids = append(ids, id)
		}
	}
	slices.Sort(ids)
	return ids
}

func (n *Node) observePeer(id string, err error) {
	n.state.Lock()
	defer n.state.Unlock()
	h := n.health[id]
	previous := h.State
	if err == nil {
		now := time.Now().UTC()
		h.LastOK, h.Misses, h.State = &now, 0, "alive"
		if previous == "unreachable" {
			h.State = "recovering"
		}
	} else {
		h.Misses++
		h.State = "suspect"
		if h.Misses >= 3 {
			h.State = "unreachable"
		}
	}
	n.health[id] = h
	if h.State != previous {
		slog.Info("peer state changed", "node", n.cfg.ID, "peer", id, "state", h.State)
	}
}

func (n *Node) handoff(ctx context.Context, _ bool) {
	n.handoffActive.Store(true)
	defer n.handoffActive.Store(false)
	ctx, span := otel.Tracer("dynamo").Start(ctx, "hinted handoff")
	defer span.End()
	hints, err := n.store.hints()
	if err != nil {
		n.recover("handoff", err)
		return
	}
	// Avoid repeating failed RPCs for every queued hint to the same target.
	failed := make(map[string]bool)
	for _, h := range hints {
		if ctx.Err() != nil {
			return
		}
		t := n.top.Load()
		targets := t.preference(h.Key, n.cfg.Replicas)
		if slices.Contains(targets, h.Target) {
			targets = []string{h.Target}
		}
		delivered := true
		for _, id := range targets {
			if failed[id] {
				delivered = false
				continue
			}
			err := n.putReplica(ctx, t, id, replicaWrite{Key: h.Key, Versions: []Version{h.Version}})
			if err != nil {
				failed[id], delivered = true, false
				n.recover("handoff", err)
			}
		}
		if delivered {
			n.recover("handoff", n.store.deleteHint(h))
		}
	}
}

type repairJob struct {
	key      string
	target   string
	versions []Version
}

type digestQuery struct {
	Topology string `json:"topology"`
	Bucket   *int   `json:"bucket,omitempty"`
}

type digestReply struct {
	Root    string            `json:"root,omitempty"`
	Buckets []string          `json:"buckets,omitempty"`
	Entries map[string]string `json:"entries,omitempty"`
}

type repairEntry struct {
	hash     string
	versions []Version
}

func (n *Node) repairEntries(t *topology, target string, bucket *int) ([bucketCount]map[string]repairEntry, error) {
	var groups [bucketCount]map[string]repairEntry
	err := n.store.scan(func(key string, versions []Version) error {
		i := bucketFor(key)
		if (bucket != nil && *bucket != i) || !slices.Contains(t.preference(key, n.cfg.Replicas), target) {
			return nil
		}
		if groups[i] == nil {
			groups[i] = make(map[string]repairEntry)
		}
		groups[i][key] = repairEntry{digest(versions), versions}
		return nil
	})
	return groups, err
}

func manifest(entries map[string]repairEntry) map[string]string {
	m := make(map[string]string, len(entries))
	for key, entry := range entries {
		m[key] = entry.hash
	}
	return m
}

func summarize(groups [bucketCount]map[string]repairEntry) digestReply {
	hashes := make([]string, bucketCount)
	for i, entries := range groups {
		hashes[i] = digest(manifest(entries))
	}
	return digestReply{Root: digest(hashes), Buckets: hashes}
}

func (n *Node) peerDigest(w http.ResponseWriter, r *http.Request) {
	var query digestQuery
	if !readJSON(w, r, &query, maxWire) {
		return
	}
	t := n.top.Load()
	if t.fingerprint != query.Topology || !t.Members[n.cfg.ID].Active {
		problem(w, http.StatusConflict, "replica topology differs")
		return
	}
	if query.Bucket != nil && (*query.Bucket < 0 || *query.Bucket >= bucketCount) {
		problem(w, http.StatusBadRequest, "invalid digest bucket")
		return
	}
	groups, err := n.repairEntries(t, n.cfg.ID, query.Bucket)
	if err != nil {
		problem(w, http.StatusInternalServerError, "could not compare replica")
		return
	}
	if query.Bucket != nil {
		respond(w, http.StatusOK, digestReply{Entries: manifest(groups[*query.Bucket])})
		return
	}
	respond(w, http.StatusOK, summarize(groups))
}

func (n *Node) repairSweep(ctx context.Context, full bool) {
	n.repairActive.Store(true)
	defer n.repairActive.Store(false)
	ctx, span := otel.Tracer("dynamo").Start(ctx, "anti-entropy sweep")
	defer span.End()
	t := n.top.Load()
	peers := n.peers(t, true)
	if len(peers) == 0 {
		return
	}
	if !full {
		i := n.nextRepair % len(peers)
		n.nextRepair = i + 1
		peers = peers[i : i+1]
	}
	for _, id := range peers {
		n.recover("anti_entropy", n.repairPeer(ctx, t, id))
	}
}

func (n *Node) repairPeer(ctx context.Context, t *topology, id string) error {
	groups, err := n.repairEntries(t, id, nil)
	if err != nil {
		return err
	}
	local := summarize(groups)
	query := digestQuery{Topology: t.fingerprint}
	var remote digestReply
	if err := n.rpc(ctx, id, t.Members[id].URL, http.MethodPost, "/peer/digest", query, &remote); err != nil {
		return err
	}
	if local.Root == remote.Root {
		return nil
	}
	if len(remote.Buckets) != bucketCount {
		return fmt.Errorf("invalid digest bucket count from %s", id)
	}
	for i, entries := range groups {
		if len(entries) == 0 || local.Buckets[i] == remote.Buckets[i] {
			continue
		}
		query.Bucket = &i
		var leaf digestReply
		if err := n.rpc(ctx, id, t.Members[id].URL, http.MethodPost, "/peer/digest", query, &leaf); err != nil {
			return err
		}
		for key, entry := range entries {
			if leaf.Entries[key] != entry.hash {
				if err := n.putReplica(ctx, t, id, replicaWrite{Key: key, Versions: entry.versions}); err != nil {
					return err
				}
			}
		}
	}
	return nil
}
