package dynamo

import (
	"log/slog"
	"maps"
	"net/http"
	"time"
)

func (n *Node) admin(handler http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !n.authorized(r) {
			problem(w, http.StatusUnauthorized, "admin authentication required")
			return
		}
		handler(w, r)
	}
}

func (n *Node) adminState(w http.ResponseWriter, r *http.Request) {
	t := n.top.Load()
	keys, hints, err := n.store.counts()
	if err != nil {
		problem(w, http.StatusInternalServerError, "could not inspect storage")
		return
	}
	n.state.Lock()
	observations := maps.Clone(n.health)
	fault := n.fault
	n.state.Unlock()
	now := time.Now().UTC()
	observations[n.cfg.ID] = health{State: "alive", LastOK: &now}
	for id := range t.Members {
		if _, seen := observations[id]; !seen {
			observations[id] = health{State: "unknown"}
		}
	}
	state := map[string]any{
		"node": n.cfg.ID, "membership": t.Membership, "health": observations, "fault": fault,
		"keys": keys, "hints": hints, "virtual_nodes_per_member": n.cfg.VNodes,
		"replicas": n.cfg.Replicas, "read_quorum": n.cfg.Read, "write_quorum": n.cfg.Write,
		"queued_read_repairs": len(n.repairs),
		"recovery":            map[string]bool{"handoff": n.handoffActive.Load(), "anti_entropy": n.repairActive.Load()},
	}
	if r.URL.Query().Get("ring") == "1" {
		state["ring"] = t.ring
	}
	respond(w, http.StatusOK, state)
}

func (n *Node) adminKey(w http.ResponseWriter, r *http.Request) {
	key := r.URL.Query().Get("key")
	if !validKey(key) {
		problem(w, http.StatusBadRequest, "invalid key")
		return
	}
	t := n.top.Load()
	versions, err := n.store.read(key)
	if err != nil {
		problem(w, http.StatusInternalServerError, "could not inspect replicas")
		return
	}
	hints, err := n.store.hints()
	if err != nil {
		problem(w, http.StatusInternalServerError, "could not inspect hints")
		return
	}
	targets := []string{}
	for _, h := range hints {
		if h.Key == key {
			targets = append(targets, h.Target)
		}
	}
	list := t.preference(key, len(t.Members))
	respond(w, http.StatusOK, map[string]any{
		"key": key, "node": n.cfg.ID, "preference": list, "owners": list[:n.cfg.Replicas],
		"versions": versions, "hint_targets": targets,
	})
}

func (n *Node) adminFault(w http.ResponseWriter, r *http.Request) {
	var fault Fault
	if !readJSON(w, r, &fault, 8192) {
		return
	}
	t := n.top.Load()
	if fault.LatencyMS < 0 || fault.LatencyMS > 10_000 || len(fault.Blocked) > len(t.Members) {
		problem(w, http.StatusBadRequest, "invalid fault settings")
		return
	}
	for _, id := range fault.Blocked {
		if _, exists := t.Members[id]; id == n.cfg.ID || !exists {
			problem(w, http.StatusBadRequest, "blocked peers must be known remote members")
			return
		}
	}
	n.state.Lock()
	n.fault = fault
	n.state.Unlock()
	slog.Info("admin fault updated", "node", n.cfg.ID, "blocked", fault.Blocked, "latency_ms", fault.LatencyMS)
	respond(w, http.StatusOK, fault)
}

type membershipChange struct {
	Epoch   uint64 `json:"epoch"`
	Action  string `json:"action"`
	Node    string `json:"node"`
	URL     string `json:"url,omitempty"`
	Confirm bool   `json:"confirm"`
}

func (n *Node) adminMembership(w http.ResponseWriter, r *http.Request) {
	var change membershipChange
	if !readJSON(w, r, &change, 8192) {
		return
	}
	n.member.Lock()
	defer n.member.Unlock()
	current := n.top.Load()
	if !current.Members[n.cfg.ID].Active {
		problem(w, http.StatusConflict, "use an active node to edit membership")
		return
	}
	if change.Epoch != current.Epoch || change.Epoch == ^uint64(0) {
		problem(w, http.StatusConflict, "membership epoch changed")
		return
	}
	m := Membership{Epoch: current.Epoch + 1, Members: maps.Clone(current.Members)}
	switch change.Action {
	case "add":
		if m.Members[change.Node].Active {
			problem(w, http.StatusConflict, "node is already active")
			return
		}
		m.Members[change.Node] = Member{URL: change.URL, Active: true}
	case "remove":
		member := m.Members[change.Node]
		if !change.Confirm || !member.Active {
			problem(w, http.StatusBadRequest, "removal requires an active member and explicit confirmation")
			return
		}
		member.Active = false
		m.Members[change.Node] = member
	default:
		problem(w, http.StatusBadRequest, "membership action must be add or remove")
		return
	}
	if err := validateMembership(m, n.cfg.Replicas); err != nil {
		problem(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := n.installLocked(m); err != nil {
		problem(w, http.StatusInternalServerError, "could not persist membership")
		return
	}
	slog.Info("admin membership updated", "node", n.cfg.ID, "action", change.Action, "member", change.Node, "epoch", m.Epoch)
	respond(w, http.StatusOK, m)
}

func (n *Node) adminMaintenance(kind string) http.HandlerFunc {
	trigger := n.handoffNow
	if kind == "repair" {
		trigger = n.repairNow
	}
	return func(w http.ResponseWriter, _ *http.Request) {
		select {
		case trigger <- struct{}{}:
		default:
		}
		slog.Info("admin maintenance requested", "node", n.cfg.ID, "operation", kind)
		respond(w, http.StatusAccepted, map[string]string{"queued": kind})
	}
}
