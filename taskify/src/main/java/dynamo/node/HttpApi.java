package dynamo.node;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.http.JsonServer;
import dynamo.http.JsonServer.Access;
import dynamo.http.JsonServer.Handler;
import dynamo.http.JsonServer.HttpError;
import dynamo.http.JsonServer.Request;
import dynamo.http.JsonServer.Response;
import dynamo.node.AntiEntropy.MerkleRequest;
import dynamo.node.Coordinator.ClientRequest;
import dynamo.node.Coordinator.ReadReply;
import dynamo.node.Coordinator.ReadRequest;
import dynamo.node.Coordinator.WriteRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Every address a node answers on. The formats are described in contracts/http-api.md. */
final class HttpApi {
    record PutBody(byte[] value, String context) {}

    record ClientOutcome(String operation, boolean success, int attempts, double durationMs) {}

    record NewMember(String nodeId, String address) {}

    record Blocked(Set<String> blockedPeers) {}

    record KeyBody(String key) {}

    private final Node node;
    private final JsonServer server;

    HttpApi(Node node, JsonServer server) {
        this.node = node;
        this.server = server;
        addClientRoutes();
        addOperatorRoutes();
        addNodeRoutes();
    }

    private static Response ok(Object body) {
        return new Response(200, body);
    }

    // ---- Clients ----

    private void addClientRoutes() {
        server.on("GET", "/health", Access.OPEN, r -> ok(Map.of("nodeId", node.id,
                "status", String.valueOf(node.membership.view().statusOf(node.id)))));
        server.on("GET", "/kv/*", Access.OPEN, r -> node.coordinator.receive(
                new ClientRequest(r.path(0), null, null, requestId(r), node.id)));
        server.on("PUT", "/kv/*", Access.OPEN, r -> {
            PutBody body = r.body(PutBody.class);
            if (body.value() == null) throw new HttpError(400, "invalid_request", "A put needs a value");
            return node.coordinator.receive(
                    new ClientRequest(r.path(0), body.value(), body.context(), requestId(r), node.id));
        });
        server.on("POST", "/client-outcomes", Access.OPEN, r -> {
            ClientOutcome[] outcomes = r.body(ClientOutcome[].class);
            if (outcomes.length > 5000) throw new HttpError(400, "invalid_request", "Too many outcomes at once");
            for (ClientOutcome o : outcomes) {
                // Only known names, so that a caller cannot create endless new metrics.
                if (Set.of("get", "put").contains(o.operation())) {
                    node.telemetry.clientOutcome(o.operation(), o.success(), Math.clamp(o.attempts(), 1, 100));
                }
            }
            return new Response(202, null);
        });
    }

    private static String requestId(Request request) {
        String given = request.header("X-Request-Id");
        if (given == null) return UUID.randomUUID().toString();
        try {
            return UUID.fromString(given).toString();
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, "invalid_request", "X-Request-Id must be a UUID");
        }
    }

    // ---- Operators ----

    private void addOperatorRoutes() {
        server.on("GET", "/admin/status", Access.OPERATOR, r -> ok(status()));
        server.on("GET", "/admin/ring", Access.OPERATOR, r -> {
            Map<String, String> positions = new LinkedHashMap<>();
            node.membership.view().ring().positions().forEach((p, owner) -> positions.put(String.format("%032x", p), owner));
            return ok(Map.of("positions", positions));
        });
        server.on("GET", "/admin/keys/*", Access.OPERATOR, r -> ok(key(r.path(0))));
        server.on("GET", "/admin/logs", Access.OPERATOR, r -> ok(Map.of(
                "events", node.events.events(), "requests", node.events.requests())));
        server.on("GET", "/admin/audit", Access.OPERATOR, r -> ok(node.audit.entries()));

        operatorAction("PUT", "/admin/config", "change settings", r -> {
            ClusterConfig updated;
            try {
                updated = node.membership.changeConfig(r.body(JsonNode.class), r.user());
            } catch (IllegalArgumentException e) {
                throw new HttpError(400, "invalid_config", e.getMessage());
            }
            return ok(Map.of("config", updated, "warnings", updated.warnings()));
        });
        operatorAction("POST", "/admin/members", "add node", r -> {
            NewMember member = r.body(NewMember.class);
            return change(() -> node.membership.add(member.nodeId(), member.address(), node.settings.virtualNodes()));
        });
        operatorAction("DELETE", "/admin/members/*", "remove node", r -> change(() -> {
            String target = r.path(0);
            boolean dead = !target.equals(node.id) && !node.detector.isReachable(target);
            return node.membership.remove(target, dead);
        }));
        operatorAction("DELETE", "/admin/hints/*", "clear hints",
                r -> ok(Map.of("cleared", node.storage.clearHints(r.path(0)))));
        operatorAction("PUT", "/admin/faults/partition", "set partition", r -> {
            Set<String> blocked = r.body(Blocked.class).blockedPeers();
            if (blocked == null || blocked.contains(node.id)) {
                throw new HttpError(400, "invalid_request", "blockedPeers must list other nodes");
            }
            node.faults.block(blocked);
            node.events.warn(blocked.isEmpty() ? "Partition healed" : "Partition: refusing traffic with " + blocked);
            return ok(Map.of("blockedPeers", blocked));
        });
        operatorAction("POST", "/admin/faults/corrupt", "corrupt copy", r -> {
            String key = r.body(KeyBody.class).key();
            if (key == null || !node.storage.corrupt(key)) {
                throw new HttpError(404, "not_found", node.id + " has no copy of this key");
            }
            node.events.warn("The local copy of " + key + " was damaged on purpose");
            return ok(Map.of("corrupted", key));
        });
    }

    /** An operator request that changes something, and so is written to the audit trail. */
    private void operatorAction(String method, String path, String action, Handler handler) {
        server.on(method, path, Access.OPERATOR, r -> {
            Object parameters = r.body().length > 0 ? r.body(JsonNode.class) : r.pathValues();
            try {
                Response response = handler.handle(r);
                node.audit.record(r.user(), action, parameters, "ok");
                return response;
            } catch (Exception e) {
                node.audit.record(r.user(), action, parameters, "refused: " + e.getMessage());
                throw e;
            }
        });
    }

    private static Response change(java.util.function.Supplier<Member> action) {
        try {
            return new Response(202, action.get());
        } catch (IllegalStateException e) {
            throw new HttpError(409, "change_refused", e.getMessage());
        }
    }

    private Map<String, Object> status() {
        Membership.View view = node.membership.view();
        Map<String, Integer> hints = new TreeMap<>();
        for (String target : node.storage.hintTargets()) hints.put(target, node.storage.hintsFor(target).size());
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("nodeId", node.id);
        status.put("clockName", node.storage.actor());
        status.put("members", view.members().values().stream()
                .sorted(java.util.Comparator.comparing(Member::nodeId)).toList());
        status.put("health", node.detector.all());
        status.put("healthViews", node.membership.healthViews());
        status.put("keys", node.storage.keys().size());
        status.put("hints", hints);
        status.put("differingRanges", node.antiEntropy.differingRanges());
        status.put("blockedPeers", node.faults.blockedPeers());
        status.put("config", node.membership.config());
        status.put("warnings", node.membership.config().warnings());
        return status;
    }

    private Map<String, Object> key(String key) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", key);
        result.put("nodeId", node.id);
        result.put("position", String.format("%032x", dynamo.core.Ring.hash(key)));
        result.put("preferenceList", node.membership.view().home(key, node.membership.config().n()));
        result.put("versions", node.storage.get(key).stream().map(Coordinator::describe).toList());
        List<Map<String, Object>> hints = new ArrayList<>();
        for (String target : node.storage.hintTargets()) {
            for (Storage.Hint h : node.storage.hintsFor(target)) {
                if (h.key().equals(key)) hints.add(Map.of("target", target, "attempts", h.attempts()));
            }
        }
        result.put("hints", hints);
        return result;
    }

    // ---- Other nodes ----

    private void addNodeRoutes() {
        fromNode("/internal/forward", r -> node.coordinator.coordinate(r.body(ClientRequest.class)));
        fromNode("/internal/read", r -> ok(new ReadReply(node.coordinator.readLocal(r.body(ReadRequest.class).key()))));
        fromNode("/internal/write", r -> {
            node.coordinator.applyWrite(r.body(WriteRequest.class));
            return ok(Map.of());
        });
        fromNode("/internal/heartbeat", r -> ok(Map.of()));
        fromNode("/internal/gossip", r -> {
            node.membership.merge(r.body(Membership.Gossip.class));
            return ok(node.gossipMessage());
        });
        fromNode("/internal/merkle", r -> ok(node.antiEntropy.answer(r.header("X-Node-Id"), r.body(MerkleRequest.class))));
        fromNode("/internal/transfer", r -> {
            TransferRequest request = r.body(TransferRequest.class);
            if (request.joiner() != null) return ok(node.rangeTransfer.pageFor(request.joiner(), request.after()));
            node.storage.applyAll(request.records());
            Map<String, List<dynamo.core.Version>> wanted = new HashMap<>();
            for (String key : request.want()) wanted.put(key, node.storage.get(key));
            return ok(new TransferReply(wanted, null));
        });
    }

    private void fromNode(String path, Handler handler) {
        server.on("POST", path, Access.CLUSTER, r -> {
            if (node.faults.isBlocked(r.header("X-Node-Id"))) {
                throw new HttpError(403, "partitioned", "This node is on the other side of a partition");
            }
            return handler.handle(r);
        });
    }
}
