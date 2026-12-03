package dynamo

import (
	"net/http"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

type metrics struct {
	handler  http.Handler
	request  *prometheus.CounterVec
	latency  *prometheus.HistogramVec
	quorum   *prometheus.HistogramVec
	storage  *prometheus.HistogramVec
	rpc      *prometheus.CounterVec
	recovery *prometheus.CounterVec
}

func newMetrics(n *Node) *metrics {
	registry := prometheus.NewRegistry()
	buckets := []float64{.001, .0025, .005, .01, .02, .035, .05, .075, .1, .15, .25, .5, 1}
	counter := func(name, help string, labels ...string) *prometheus.CounterVec {
		return prometheus.NewCounterVec(prometheus.CounterOpts{Name: "dynamo_" + name, Help: help}, labels)
	}
	histogram := func(name, help string, labels ...string) *prometheus.HistogramVec {
		return prometheus.NewHistogramVec(prometheus.HistogramOpts{
			Name: "dynamo_" + name, Help: help, Buckets: buckets,
		}, labels)
	}
	gauge := func(name, help string, collect func() float64) {
		registry.MustRegister(prometheus.NewGaugeFunc(prometheus.GaugeOpts{
			Name: "dynamo_" + name, Help: help,
		}, collect))
	}
	m := &metrics{
		handler:  promhttp.HandlerFor(registry, promhttp.HandlerOpts{}),
		request:  counter("requests_total", "Client operations by method and response code.", "method", "code"),
		latency:  histogram("request_seconds", "Client operation latency.", "method"),
		quorum:   histogram("quorum_seconds", "Time to gather replica responses.", "method", "reached"),
		storage:  histogram("storage_commit_seconds", "Durable replica storage latency.", "result"),
		rpc:      counter("peer_rpc_total", "Internal network calls.", "route", "result"),
		recovery: counter("recovery_total", "Recovery outcomes.", "operation", "result"),
	}
	registry.MustRegister(m.request, m.latency, m.quorum, m.storage, m.rpc, m.recovery, prometheus.NewGoCollector())
	gauge("membership_epoch", "Current membership epoch.", func() float64 {
		return float64(n.top.Load().Epoch)
	})
	gauge("replica_keys", "Number of ordinary local replica keys.", func() float64 {
		keys, _, _ := n.store.counts()
		return float64(keys)
	})
	gauge("pending_hints", "Count of durable handoff records.", func() float64 {
		_, hints, _ := n.store.counts()
		return float64(hints)
	})
	gauge("unreachable_peers", "Peers marked unreachable by local heartbeat checks.", func() float64 {
		n.state.Lock()
		defer n.state.Unlock()
		count := 0
		for id, member := range n.top.Load().Members {
			if member.Active && n.health[id].State == "unreachable" {
				count++
			}
		}
		return float64(count)
	})
	return m
}
