package dynamo

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"time"
)

type replicaWrite struct {
	Key      string    `json:"key"`
	Versions []Version `json:"versions"`
	HintFor  string    `json:"hint_for,omitempty"`
}

type writeResponse struct {
	Acknowledged []string `json:"acknowledged"`
	Context      string   `json:"context"`
}

type readResponse struct {
	Versions []Version `json:"versions"`
	Context  string    `json:"context"`
	ReadFrom []string  `json:"read_from"`
}

func encodeContext(clock Clock) string {
	raw, _ := json.Marshal(clock)
	return base64.RawURLEncoding.EncodeToString(raw)
}

func decodeContext(encoded string) (Clock, error) {
	clock := Clock{}
	if encoded == "" {
		return clock, nil
	}
	if len(encoded) > 16_384 {
		return nil, errors.New("causal context is too large")
	}
	raw, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil || json.Unmarshal(raw, &clock) != nil || clock == nil || !validClock(clock) {
		return nil, errors.New("invalid causal context")
	}
	return clock, nil
}

func valuePath(key string) string {
	return "/peer/value?key=" + url.QueryEscape(key)
}

func (n *Node) getReplica(ctx context.Context, t *topology, id, key string) ([]Version, error) {
	if id == n.cfg.ID {
		return n.store.read(key)
	}
	var versions []Version
	err := n.rpc(ctx, id, t.Members[id].URL, http.MethodGet, valuePath(key), nil, &versions)
	return versions, err
}

func (n *Node) putReplica(ctx context.Context, t *topology, id string, write replicaWrite) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if id == n.cfg.ID {
		return n.persist(write)
	}
	return n.rpc(ctx, id, t.Members[id].URL, http.MethodPut, "/peer/value", write, nil)
}

func (n *Node) persist(write replicaWrite) (err error) {
	start := time.Now()
	defer func() {
		result := "ok"
		if err != nil {
			result = "error"
		}
		n.metrics.storage.WithLabelValues(result).Observe(time.Since(start).Seconds())
	}()
	if write.HintFor != "" {
		return n.store.saveHint(Hint{
			Key: write.Key, Target: write.HintFor, Version: write.Versions[0], Since: time.Now().UTC(),
		})
	}
	return n.store.write(write.Key, write.Versions)
}

func (n *Node) handleWrite(w http.ResponseWriter, r *http.Request) {
	key := r.PathValue("key")
	body := http.MaxBytesReader(w, r.Body, maxValue)
	defer body.Close()
	value, err := io.ReadAll(body)
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			problem(w, http.StatusRequestEntityTooLarge, "value exceeds 4096 bytes")
			return
		}
		problem(w, http.StatusBadRequest, "could not read value")
		return
	}
	clock, err := decodeContext(r.Header.Get("X-Dynamo-Context"))
	if err == nil && len(clock) == 128 && clock[n.store.actor] == 0 {
		err = errors.New("causal context has no room for another writer")
	}
	if err != nil {
		problem(w, http.StatusBadRequest, err.Error())
		return
	}
	ctx := r.Context()
	if ctx.Err() != nil {
		problem(w, http.StatusServiceUnavailable, "write outcome unknown")
		return
	}
	t := n.top.Load()
	if !t.Members[n.cfg.ID].Active {
		problem(w, http.StatusServiceUnavailable, "node is outside the active ring")
		return
	}
	version, err := n.store.newVersion(value, clock)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "could not allocate write version")
		return
	}
	start := time.Now()
	acks := n.replicate(ctx, t, key, version)
	success := len(acks) >= n.cfg.Write
	n.recordQuorum(http.MethodPut, start, success)
	if !success {
		respond(w, http.StatusServiceUnavailable, struct {
			Error   string `json:"error"`
			Outcome string `json:"outcome"`
			writeResponse
		}{"write quorum unavailable", "unknown", writeResponse{acks, encodeContext(version.Clock)}})
		return
	}
	respond(w, http.StatusOK, writeResponse{acks, encodeContext(version.Clock)})
}

func (n *Node) replicate(ctx context.Context, t *topology, key string, version Version) []string {
	list := t.preference(key, len(t.Members))
	write := replicaWrite{Key: key, Versions: []Version{version}}
	acks := make([]string, 0, n.cfg.Replicas)
	failed := make([]string, 0, n.cfg.Replicas)
	for _, result := range fanout(list[:n.cfg.Replicas], func(id string) (struct{}, error) {
		return struct{}{}, n.putReplica(ctx, t, id, write)
	}) {
		if result.err != nil {
			failed = append(failed, result.id)
		} else {
			acks = append(acks, result.id)
		}
	}
	slices.Sort(failed)
	for i := n.cfg.Replicas; len(failed) > 0 && i < len(list) && ctx.Err() == nil; {
		size := min(len(failed), len(list)-i)
		targets := make(map[string]string, size)
		fallbacks := list[i : i+size]
		for j, fallback := range fallbacks {
			targets[fallback] = failed[j]
		}
		failed = failed[size:]
		for _, result := range fanout(fallbacks, func(id string) (struct{}, error) {
			hinted := write
			hinted.HintFor = targets[id]
			return struct{}{}, n.putReplica(ctx, t, id, hinted)
		}) {
			if result.err != nil {
				failed = append(failed, targets[result.id])
			} else {
				acks = append(acks, result.id)
			}
		}
		i += size
	}
	slices.Sort(acks)
	return acks
}

func (n *Node) handleRead(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	key := r.PathValue("key")
	t := n.top.Load()
	list := t.preference(key, len(t.Members))
	query := func(id string) ([]Version, error) { return n.getReplica(ctx, t, id, key) }
	start := time.Now()
	primary := fanout(list[:n.cfg.Replicas], query)
	results := primary
	for _, result := range primary {
		if result.err != nil && ctx.Err() == nil {
			results = append(results, fanout(list[n.cfg.Replicas:], query)...)
			break
		}
	}
	readFrom := make([]string, 0, len(results))
	groups := make([][]Version, 0, len(results))
	for _, result := range results {
		if result.err == nil {
			readFrom = append(readFrom, result.id)
			groups = append(groups, result.value)
		}
	}
	success := len(readFrom) >= n.cfg.Read
	n.recordQuorum(http.MethodGet, start, success)
	if !success {
		problem(w, http.StatusServiceUnavailable, "read quorum unavailable")
		return
	}
	versions := mergeVersions(groups...)
	clock := Clock{}
	for _, version := range versions {
		mergeClock(clock, version.Clock)
	}
	code := http.StatusOK
	if len(versions) == 0 {
		code = http.StatusNotFound
	}
	slices.Sort(readFrom)
	respond(w, code, readResponse{versions, encodeContext(clock), readFrom})
	for _, result := range primary {
		if result.err == nil && len(versions) != 0 && digest(versions) != digest(result.value) {
			select {
			case n.repairs <- repairJob{key, result.id, versions}:
			default:
				n.metrics.recovery.WithLabelValues("read_repair", "dropped").Inc()
			}
		}
	}
}

func (n *Node) peerRead(w http.ResponseWriter, r *http.Request) {
	key := r.URL.Query().Get("key")
	if !validKey(key) {
		problem(w, http.StatusBadRequest, "invalid key")
		return
	}
	versions, err := n.store.read(key)
	if err != nil {
		problem(w, http.StatusInternalServerError, "could not read replica")
		return
	}
	respond(w, http.StatusOK, versions)
}

func (n *Node) peerWrite(w http.ResponseWriter, r *http.Request) {
	var write replicaWrite
	if !readJSON(w, r, &write, maxWire) {
		return
	}
	if !validKey(write.Key) || len(write.Versions) == 0 ||
		(write.HintFor != "" && (!identifier.MatchString(write.HintFor) || len(write.Versions) != 1)) {
		problem(w, http.StatusBadRequest, "invalid replica write")
		return
	}
	for _, version := range write.Versions {
		if len(version.Value) > maxValue || len(version.Clock) == 0 || !validClock(version.Clock) {
			problem(w, http.StatusBadRequest, "invalid replica version")
			return
		}
	}
	if err := n.persist(write); err != nil {
		problem(w, http.StatusInternalServerError, "could not commit replica")
		return
	}
	respond(w, http.StatusOK, map[string]string{"stored": n.cfg.ID})
}

func (n *Node) recordQuorum(method string, start time.Time, success bool) {
	n.metrics.quorum.WithLabelValues(method, fmt.Sprint(success)).Observe(time.Since(start).Seconds())
}
