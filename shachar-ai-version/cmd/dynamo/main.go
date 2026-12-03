package main

import (
	"context"
	"crypto/subtle"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"shachar-dynamo/internal/dynamo"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/sdk/resource"
	tracesdk "go.opentelemetry.io/otel/sdk/trace"
)

func env(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

func run() error {
	id := env("NODE_ID", "n1")
	origins := env("MEMBERS", "n1=http://127.0.0.1:8181,n2=http://127.0.0.1:8182,n3=http://127.0.0.1:8183,n4=http://127.0.0.1:8184,n5=http://127.0.0.1:8185")
	cfg := dynamo.Config{
		ID: id, Directory: env("DATA_DIR", ".local/"+id), Token: env("ADMIN_TOKEN", "local-demo-token"),
		Initial: dynamo.Membership{Epoch: 1, Members: make(map[string]dynamo.Member)},
	}
	for _, origin := range strings.Split(origins, ",") {
		member, address, ok := strings.Cut(origin, "=")
		if _, exists := cfg.Initial.Members[member]; !ok || exists {
			return errors.New("MEMBERS must contain unique id=http://host:port entries")
		}
		cfg.Initial.Members[member] = dynamo.Member{URL: address, Active: true}
	}
	for _, option := range []struct {
		name, fallback string
		target         *int
	}{
		{"N", "3", &cfg.Replicas}, {"R", "2", &cfg.Read}, {"W", "2", &cfg.Write},
		{"VNODES", "128", &cfg.VNodes},
	} {
		value, err := strconv.Atoi(env(option.name, option.fallback))
		if err != nil {
			return fmt.Errorf("%s: %w", option.name, err)
		}
		*option.target = value
	}
	for _, option := range []struct {
		name, fallback string
		target         *time.Duration
	}{
		{"REQUEST_TIMEOUT", "750ms", &cfg.Deadline}, {"PEER_TIMEOUT", "175ms", &cfg.PeerTimeout},
		{"GOSSIP_PERIOD", "1s", &cfg.GossipPeriod}, {"HANDOFF_PERIOD", "2s", &cfg.HandoffPeriod},
		{"REPAIR_PERIOD", "3s", &cfg.RepairPeriod},
	} {
		value, err := time.ParseDuration(env(option.name, option.fallback))
		if err != nil {
			return fmt.Errorf("%s: %w", option.name, err)
		}
		*option.target = value
	}

	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	otel.SetTextMapPropagator(propagation.TraceContext{})
	if os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT") != "" || os.Getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT") != "" {
		exporter, err := otlptracehttp.New(ctx)
		if err != nil {
			return err
		}
		provider := tracesdk.NewTracerProvider(
			tracesdk.WithBatcher(exporter),
			tracesdk.WithSampler(tracesdk.ParentBased(tracesdk.TraceIDRatioBased(.1))),
			tracesdk.WithResource(resource.NewSchemaless(attribute.String("service.name", "dynamo-"+id))),
		)
		defer func() {
			shutdown, stop := context.WithTimeout(context.Background(), 3*time.Second)
			defer stop()
			if err := provider.Shutdown(shutdown); err != nil {
				slog.Warn("trace shutdown", "error", err)
			}
		}()
		otel.SetTracerProvider(provider)
	}

	node, err := dynamo.Open(cfg)
	if err != nil {
		return err
	}
	node.Run(ctx)
	defer func() {
		cancel()
		if err := node.Close(); err != nil {
			slog.Error("storage close", "error", err)
		}
	}()
	var handler http.Handler = node
	if key := os.Getenv("LOCAL_CONTROL_TOKEN"); key != "" {
		mux := http.NewServeMux()
		mux.Handle("/", node)
		mux.HandleFunc("/_local/control", func(w http.ResponseWriter, r *http.Request) {
			if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+key)) != 1 {
				http.Error(w, "local control authentication required", http.StatusUnauthorized)
				return
			}
			switch r.Method {
			case http.MethodGet:
				w.WriteHeader(http.StatusNoContent)
			case http.MethodPost:
				defer cancel()
				w.WriteHeader(http.StatusNoContent)
			default:
				w.WriteHeader(http.StatusMethodNotAllowed)
			}
		})
		handler = mux
	}
	server := &http.Server{
		Addr: env("LISTEN", "127.0.0.1:8181"), Handler: handler, ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout: 4 * time.Second, WriteTimeout: cfg.Deadline + 4*time.Second, IdleTimeout: 30 * time.Second,
		MaxHeaderBytes: 24 << 10,
	}
	done := make(chan error, 1)
	go func() {
		slog.Info("node listening", "node", id, "address", server.Addr)
		done <- server.ListenAndServe()
	}()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		shutdown, stop := context.WithTimeout(context.Background(), cfg.Deadline+5*time.Second)
		defer stop()
		if err := server.Shutdown(shutdown); err != nil {
			return errors.Join(err, server.Close())
		}
		return nil
	}
}

func main() {
	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stderr, nil)))
	if err := run(); err != nil {
		slog.Error("node exited", "error", err)
		os.Exit(1)
	}
}
