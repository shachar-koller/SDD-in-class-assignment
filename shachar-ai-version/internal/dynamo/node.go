package dynamo

import (
	"bytes"
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/trace"
)

const (
	maxValue = 4096
	maxWire  = 8 << 20
)

type Config struct {
	ID, Directory, Token          string
	Initial                       Membership
	Replicas, Read, Write, VNodes int
	Deadline, PeerTimeout         time.Duration
	GossipPeriod, HandoffPeriod   time.Duration
	RepairPeriod                  time.Duration
}

type health struct {
	State  string     `json:"state"`
	LastOK *time.Time `json:"last_ok,omitempty"`
	Misses int        `json:"misses"`
}

type Fault struct {
	Blocked   []string `json:"blocked"`
	LatencyMS int      `json:"latency_ms"`
}

type Node struct {
	cfg    Config
	store  *store
	top    atomic.Pointer[topology]
	member sync.Mutex

	state  sync.Mutex
	health map[string]health
	fault  Fault

	client                      *http.Client
	mux                         *http.ServeMux
	slots                       chan struct{}
	repairs                     chan repairJob
	handoffNow, repairNow       chan struct{}
	nextRepair                  int
	handoffActive, repairActive atomic.Bool
	metrics                     *metrics
	workers                     sync.WaitGroup
}

func Open(cfg Config) (*Node, error) {
	if !identifier.MatchString(cfg.ID) || cfg.Token == "" || cfg.Replicas < 1 ||
		cfg.Read < 1 || cfg.Read > cfg.Replicas || cfg.Write < 1 || cfg.Write > cfg.Replicas ||
		cfg.VNodes < 1 || cfg.VNodes > 4096 || cfg.PeerTimeout <= 0 || cfg.Deadline < 2*cfg.PeerTimeout ||
		cfg.GossipPeriod <= 0 || cfg.HandoffPeriod <= 0 || cfg.RepairPeriod <= 0 {
		return nil, errors.New("invalid node configuration")
	}
	if err := validateMembership(cfg.Initial, cfg.Replicas); err != nil {
		return nil, err
	}
	s, err := openStore(cfg.Directory)
	if err != nil {
		return nil, err
	}
	m, err := s.membership(cfg.Initial)
	if err == nil {
		err = validateMembership(m, cfg.Replicas)
	}
	if err != nil {
		s.db.Close()
		return nil, err
	}
	transport := &http.Transport{
		MaxIdleConns: 128, MaxIdleConnsPerHost: 32, IdleConnTimeout: 60 * time.Second,
		MaxConnsPerHost: 64,
	}
	n := &Node{
		cfg: cfg, store: s, health: make(map[string]health),
		client: &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}},
		mux: http.NewServeMux(), slots: make(chan struct{}, 128),
		repairs:    make(chan repairJob, 256),
		handoffNow: make(chan struct{}, 1), repairNow: make(chan struct{}, 1),
	}
	n.top.Store(newTopology(m, cfg.VNodes))
	n.metrics = newMetrics(n)
	n.routes()
	return n, nil
}

func (n *Node) Close() error {
	n.workers.Wait()
	n.client.CloseIdleConnections()
	return n.store.db.Close()
}

func (n *Node) routes() {
	n.mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		respond(w, http.StatusOK, map[string]string{"node": n.cfg.ID})
	})
	n.mux.Handle("GET /metrics", n.metrics.handler)
	n.mux.HandleFunc("GET /kv/{key}", n.public(n.handleRead))
	n.mux.HandleFunc("PUT /kv/{key}", n.public(n.handleWrite))
	n.mux.HandleFunc("GET /peer/value", n.peer(n.peerRead))
	n.mux.HandleFunc("PUT /peer/value", n.peer(n.peerWrite))
	n.mux.HandleFunc("POST /peer/gossip", n.peer(n.peerGossip))
	n.mux.HandleFunc("POST /peer/digest", n.peer(n.peerDigest))
	n.mux.HandleFunc("GET /admin/state", n.admin(n.adminState))
	n.mux.HandleFunc("GET /admin/key", n.admin(n.adminKey))
	n.mux.HandleFunc("PUT /admin/fault", n.admin(n.adminFault))
	n.mux.HandleFunc("PUT /admin/membership", n.admin(n.adminMembership))
	n.mux.HandleFunc("POST /admin/handoff", n.admin(n.adminMaintenance("handoff")))
	n.mux.HandleFunc("POST /admin/repair", n.admin(n.adminMaintenance("repair")))
}

type responseStatus struct {
	http.ResponseWriter
	code int
}

func (w *responseStatus) WriteHeader(code int) {
	w.code = code
	w.ResponseWriter.WriteHeader(code)
}

func (n *Node) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if !strings.HasPrefix(r.URL.Path, "/kv/") && !strings.HasPrefix(r.URL.Path, "/peer/") &&
		!strings.HasPrefix(r.URL.Path, "/admin/") {
		n.mux.ServeHTTP(w, r)
		return
	}
	handler, pattern := n.mux.Handler(r)
	if pattern == "" {
		handler.ServeHTTP(w, r)
		return
	}
	ctx := otel.GetTextMapPropagator().Extract(r.Context(), propagation.HeaderCarrier(r.Header))
	ctx, span := otel.Tracer("dynamo").Start(ctx, pattern, trace.WithSpanKind(trace.SpanKindServer))
	defer span.End()
	span.SetAttributes(attribute.String("dynamo.node", n.cfg.ID))
	status := &responseStatus{ResponseWriter: w, code: http.StatusOK}
	// ServeMux resolves PathValue when dispatching, including escaped keys.
	n.mux.ServeHTTP(status, r.WithContext(ctx))
	span.SetAttributes(attribute.Int("http.response.status_code", status.code))
}

func respond(w http.ResponseWriter, code int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(value)
}

func problem(w http.ResponseWriter, code int, message string) {
	respond(w, code, map[string]string{"error": message})
}

func readJSON(w http.ResponseWriter, r *http.Request, into any, limit int64) bool {
	body := http.MaxBytesReader(w, r.Body, limit)
	defer body.Close()
	decoder := json.NewDecoder(body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(into); err != nil || decoder.Decode(new(any)) != io.EOF {
		problem(w, http.StatusBadRequest, "invalid or oversized JSON")
		return false
	}
	return true
}

func (n *Node) public(handler http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		status := &responseStatus{ResponseWriter: w, code: http.StatusOK}
		defer func() {
			elapsed := time.Since(start)
			n.metrics.request.WithLabelValues(r.Method, fmt.Sprint(status.code)).Inc()
			n.metrics.latency.WithLabelValues(r.Method).Observe(elapsed.Seconds())
			if status.code >= 500 {
				slog.Warn("client request failed", "method", r.Method, "status", status.code,
					"elapsed_ms", elapsed.Milliseconds(), "trace", trace.SpanContextFromContext(r.Context()).TraceID().String())
			}
		}()
		if !n.top.Load().Members[n.cfg.ID].Active {
			problem(status, http.StatusServiceUnavailable, "node is outside the active ring")
			return
		}
		if !validKey(r.PathValue("key")) {
			problem(status, http.StatusBadRequest, "invalid key")
			return
		}
		select {
		case n.slots <- struct{}{}:
			defer func() { <-n.slots }()
		default:
			problem(status, http.StatusServiceUnavailable, "coordinator is busy")
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), n.cfg.Deadline)
		defer cancel()
		handler(status, r.WithContext(ctx))
	}
}

func (n *Node) authorized(r *http.Request) bool {
	return subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+n.cfg.Token)) == 1
}

func (n *Node) peer(handler http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !n.authorized(r) || !identifier.MatchString(r.Header.Get("X-Dynamo-Node")) {
			problem(w, http.StatusUnauthorized, "peer authentication required")
			return
		}
		if slices.Contains(n.currentFault().Blocked, r.Header.Get("X-Dynamo-Node")) {
			problem(w, http.StatusServiceUnavailable, "experimental link is blocked")
			return
		}
		handler(w, r)
	}
}

func (n *Node) currentFault() Fault {
	n.state.Lock()
	defer n.state.Unlock()
	return n.fault
}

func (n *Node) rpc(ctx context.Context, id, origin, method, path string, input, output any) (err error) {
	ctx, cancel := context.WithTimeout(ctx, n.cfg.PeerTimeout)
	defer cancel()
	route, _, _ := strings.Cut(path, "?")
	ctx, span := otel.Tracer("dynamo").Start(ctx, method+" "+route, trace.WithSpanKind(trace.SpanKindClient))
	defer span.End()
	span.SetAttributes(attribute.String("dynamo.peer", id))
	defer func() {
		result := "ok"
		if err != nil {
			span.RecordError(err)
			result = "error"
		}
		n.metrics.rpc.WithLabelValues(route, result).Inc()
	}()
	fault := n.currentFault()
	if slices.Contains(fault.Blocked, id) {
		return errors.New("experimental link is blocked")
	}
	if fault.LatencyMS > 0 {
		timer := time.NewTimer(time.Duration(fault.LatencyMS) * time.Millisecond)
		defer timer.Stop()
		select {
		case <-timer.C:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	var body io.Reader
	if input != nil {
		raw, err := json.Marshal(input)
		if err != nil {
			return err
		}
		body = bytes.NewReader(raw)
	}
	request, err := http.NewRequestWithContext(ctx, method, origin+path, body)
	if err != nil {
		return err
	}
	request.Header.Set("X-Dynamo-Node", n.cfg.ID)
	request.Header.Set("Authorization", "Bearer "+n.cfg.Token)
	request.Header.Set("Content-Type", "application/json")
	otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(request.Header))
	response, err := n.client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	wire := io.LimitReader(response.Body, maxWire+1)
	if response.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, wire)
		return fmt.Errorf("peer returned HTTP %d", response.StatusCode)
	}
	if output != nil {
		decoder := json.NewDecoder(wire)
		if err := decoder.Decode(output); err != nil {
			return err
		}
		if decoder.Decode(new(any)) != io.EOF {
			return errors.New("invalid peer response")
		}
		return nil
	}
	_, err = io.Copy(io.Discard, wire)
	return err
}

type peerResult[T any] struct {
	id    string
	value T
	err   error
}

func fanout[T any](ids []string, operation func(string) (T, error)) []peerResult[T] {
	results := make(chan peerResult[T], len(ids))
	for _, id := range ids {
		go func() {
			value, err := operation(id)
			results <- peerResult[T]{id, value, err}
		}()
	}
	collected := make([]peerResult[T], 0, len(ids))
	for range ids {
		// Each RPC observes the parent deadline. Collect completions before
		// releasing any storage used by an in-flight local operation.
		collected = append(collected, <-results)
	}
	return collected
}
