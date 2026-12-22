package dynamo.control;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.core.Json;
import dynamo.http.JsonServer;
import dynamo.http.JsonServer.Access;
import dynamo.http.JsonServer.Credentials;
import dynamo.http.JsonServer.Handler;
import dynamo.http.JsonServer.HttpError;
import dynamo.http.JsonServer.Response;
import dynamo.node.AuditLog;
import dynamo.node.NodeMain;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A helper for the demo that is outside the storage cluster: it kills and starts node containers,
 * splits the cluster on request, and serves the web pages. Gets and puts never pass through it.
 */
public final class ControlMain {
    /**
     * @param nodeUrl       node address with %s for the node ID, as seen from this service
     * @param nodeAddress   host and port that nodes use for each other, with %s for the node ID
     * @param prometheusUrl where to ask for metrics
     */
    record Settings(int port, Credentials credentials, String nodeUrl, String nodeAddress, String prometheusUrl, Path auditFile) {}

    record NodeIds(List<String> nodeIds) {}

    record Groups(List<List<String>> groups) {}

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "json", "application/json");

    /** The only questions that are ever passed on to Prometheus. */
    private static final Map<String, String> QUERIES = queries();

    private final Settings settings;
    private final Docker docker;
    private final AuditLog audit;
    private final JsonServer server;
    private final String login;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1)).build();

    ControlMain(Settings settings, Docker docker) throws IOException {
        this.settings = settings;
        this.docker = docker;
        audit = new AuditLog(settings.auditFile(), "control");
        login = JsonServer.basicAuth(settings.credentials().user(), settings.credentials().password());
        server = new JsonServer(settings.port(), settings.credentials());

        server.on("GET", "/", Access.OPEN, r -> page("index.html"));
        // Tells the local copy of the pages which ports the nodes use. The hosted copy has no such file.
        server.on("GET", "/cluster.json", Access.OPEN, r -> ok(Map.of("nodePortPrefix", NodeMain.env("NODE_PORT_PREFIX", "808"))));
        server.on("GET", "/*", Access.OPEN, r -> page(r.path(0)));
        server.on("GET", "/control/nodes", Access.OPERATOR, r -> ok(docker.states()));
        server.on("GET", "/control/audit", Access.OPERATOR, r -> ok(audit.entries()));
        server.on("GET", "/control/metrics", Access.OPERATOR, r -> ok(metrics()));
        action("/control/nodes/kill", "kill nodes", r -> kill(r.body(NodeIds.class).nodeIds()));
        action("/control/nodes/add", "add node", r -> addNode());
        action("/control/nodes/*/start", "start node", r -> {
            requireKnown(List.of(r.path(0)));
            docker.start(r.path(0));
            return ok(Map.of("started", r.path(0)));
        });
        action("/control/partition", "split cluster", r -> split(r.body(Groups.class).groups()));
        action("/control/heal", "heal partition", r -> heal());
    }

    public static void main(String[] args) throws IOException {
        Settings settings = new Settings(Integer.parseInt(NodeMain.env("PORT", "8090")), NodeMain.credentials(),
                NodeMain.env("NODE_URL", "http://%s:8080"), NodeMain.env("NODE_ADDRESS", "%s:8080"),
                NodeMain.env("PROMETHEUS_URL", "http://prometheus:9090"), Path.of(NodeMain.env("DATA_DIR", "/data"), "audit.log"));
        ControlMain control = new ControlMain(settings, new Docker.CommandLine());
        control.start();
        System.out.println("The console is ready on port " + control.port());
    }

    void start() {
        server.start();
    }

    int port() {
        return server.port();
    }

    void stop() {
        server.stop();
    }

    private static Response ok(Object body) {
        return new Response(200, body);
    }

    private void action(String path, String name, Handler handler) {
        server.on("POST", path, Access.OPERATOR, r -> {
            Object parameters = r.body().length > 2 ? r.body(JsonNode.class) : r.pathValues();
            try {
                Response response = handler.handle(r);
                audit.record(r.user(), name, parameters, response.status() == 207 ? "partly done: " + response.body() : "ok");
                return response;
            } catch (Exception e) {
                audit.record(r.user(), name, parameters, "failed: " + e.getMessage());
                throw e;
            }
        });
    }

    // ---- Containers ----

    /** Only existing node containers can be named, so nothing else on this computer can be touched. */
    private void requireKnown(List<String> nodeIds) throws IOException {
        if (nodeIds == null || nodeIds.isEmpty()) throw new HttpError(400, "invalid_request", "Name at least one node");
        Set<String> known = docker.states().keySet();
        for (String id : nodeIds) {
            if (id == null || !known.contains(id)) throw new HttpError(400, "unknown_node", "There is no node called " + id);
        }
    }

    private Response kill(List<String> nodeIds) throws IOException {
        requireKnown(nodeIds);
        for (String id : new TreeSet<>(nodeIds)) docker.kill(id);
        return ok(Map.of("killed", nodeIds));
    }

    /** Starts the next spare container and asks the cluster to let it join. */
    private Response addNode() throws Exception {
        Map<String, String> states = docker.states();
        JsonNode status = status(states);
        Set<String> members = members(status);
        String spare = states.keySet().stream().filter(id -> !members.contains(id)).findFirst().orElseThrow(() ->
                new HttpError(409, "no_spare_nodes", "There is no spare node. Create them with: "
                        + "docker compose --profile spare create node6 node7 node8"));
        if (!"running".equals(states.get(spare))) docker.start(spare);
        String contact = status.path("nodeId").asText();
        HttpResponse<byte[]> reply = send("POST", contact, "/admin/members",
                Map.of("nodeId", spare, "address", String.format(settings.nodeAddress(), spare)));
        JsonNode answer = Json.MAPPER.readTree(reply.body());
        if (reply.statusCode() != 202) throw new HttpError(409, "change_refused", answer.path("message").asText());
        return new Response(202, answer);
    }

    // ---- Partitions ----

    private Response split(List<List<String>> groups) throws IOException {
        if (groups == null || groups.size() != 2 || groups.get(0).isEmpty() || groups.get(1).isEmpty()) {
            throw new HttpError(400, "invalid_request", "Give two groups of nodes");
        }
        Set<String> left = new TreeSet<>(groups.get(0));
        Set<String> right = new TreeSet<>(groups.get(1));
        List<String> all = new ArrayList<>(left);
        all.addAll(right);
        requireKnown(all);
        if (new HashSet<>(all).size() != all.size()) throw new HttpError(400, "invalid_request", "A node can be in only one group");
        JsonNode status = status(docker.states());
        Set<String> missing = members(status);
        missing.removeAll(all);
        if (!missing.isEmpty()) throw new HttpError(400, "invalid_request", "These nodes are in neither group: " + missing);

        List<String> warnings = new ArrayList<>();
        int w = status.path("config").path("w").asInt();
        for (Set<String> group : List.of(left, right)) {
            if (group.size() < w) warnings.add(group + " has fewer than W=" + w + " nodes, so it cannot accept writes");
        }
        Map<String, Set<String>> blocked = new LinkedHashMap<>();
        left.forEach(id -> blocked.put(id, right));
        right.forEach(id -> blocked.put(id, left));
        return applyPartition(blocked, warnings);
    }

    private Response heal() throws IOException {
        Map<String, Set<String>> blocked = new LinkedHashMap<>();
        docker.states().forEach((id, state) -> { if (state.equals("running")) blocked.put(id, Set.of()); });
        return applyPartition(blocked, List.of());
    }

    private Response applyPartition(Map<String, Set<String>> blockedPeers, List<String> warnings) {
        List<String> failed = new ArrayList<>();
        blockedPeers.forEach((id, blocked) -> {
            try {
                if (send("PUT", id, "/admin/faults/partition", Map.of("blockedPeers", blocked)).statusCode() != 200) failed.add(id);
            } catch (IOException e) {
                failed.add(id);
            }
        });
        return new Response(failed.isEmpty() ? 200 : 207, Map.of("failed", failed, "warnings", warnings));
    }

    // ---- Talking to nodes ----

    /** The status of the first node that answers and is part of the cluster. */
    private JsonNode status(Map<String, String> states) {
        for (Map.Entry<String, String> node : states.entrySet()) {
            if (!node.getValue().equals("running")) continue;
            try {
                HttpResponse<byte[]> reply = send("GET", node.getKey(), "/admin/status", null);
                JsonNode status = Json.MAPPER.readTree(reply.body());
                if (reply.statusCode() == 200 && members(status).contains(node.getKey())) return status;
            } catch (IOException e) {
                // Ask the next one.
            }
        }
        throw new HttpError(503, "no_nodes", "No node is answering");
    }

    private static Set<String> members(JsonNode status) {
        Set<String> members = new TreeSet<>();
        for (JsonNode m : status.path("members")) {
            if (!m.path("status").asText().equals("REMOVED")) members.add(m.path("nodeId").asText());
        }
        return members;
    }

    private HttpResponse<byte[]> send(String method, String nodeId, String path, Object body) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(String.format(settings.nodeUrl(), nodeId) + path))
                .timeout(Duration.ofSeconds(3)).header("Authorization", login)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(Json.bytes(body))).build());
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws IOException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    // ---- Metrics ----

    private static Map<String, String> queries() {
        Map<String, String> q = new LinkedHashMap<>();
        for (String op : List.of("get", "put")) {
            q.put("rate_" + op, "sum(rate(dynamo_requests_total{operation=\"" + op + "\"}[30s]))");
            for (int p : new int[] {50, 95, 99}) {
                q.put("p" + p + "_" + op, "1000 * histogram_quantile(" + p / 100.0
                        + ", sum by (le) (rate(dynamo_request_duration_seconds_bucket{operation=\"" + op + "\"}[30s])))");
            }
            q.put("availability_" + op, "100 * (sum(rate(dynamo_client_requests_total{operation=\"" + op
                    + "\",outcome=\"success\"}[1m])) or vector(0)) / sum(rate(dynamo_client_requests_total{operation=\"" + op + "\"}[1m]))");
        }
        q.put("hints", "sum(dynamo_pending_hints)");
        q.put("siblings", "sum(rate(dynamo_siblings_total[30s])) * 60");
        q.put("retries", "sum(rate(dynamo_client_retries_total[30s])) * 60");
        q.put("differing_ranges", "sum(dynamo_differing_ranges)");
        return q;
    }

    /** The last ten minutes of each series, as [seconds, value] pairs. */
    private Map<String, Object> metrics() throws IOException {
        long now = System.currentTimeMillis() / 5000 * 5;
        Map<String, Object> series = new LinkedHashMap<>();
        for (Map.Entry<String, String> query : QUERIES.entrySet()) {
            String url = settings.prometheusUrl() + "/api/v1/query_range?query="
                    + URLEncoder.encode(query.getValue(), StandardCharsets.UTF_8) + "&start=" + (now - 600) + "&end=" + now + "&step=5";
            JsonNode reply;
            try {
                reply = Json.MAPPER.readTree(send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).build()).body());
            } catch (IOException e) {
                throw new HttpError(503, "metrics_unavailable", "Prometheus is not answering. The store itself is not affected.");
            }
            List<double[]> points = new ArrayList<>();
            for (JsonNode point : reply.path("data").path("result").path(0).path("values")) {
                double value = Double.parseDouble(point.path(1).asText("NaN"));
                if (Double.isFinite(value)) points.add(new double[] {point.path(0).asDouble(), value});
            }
            series.put(query.getKey(), points);
        }
        return Map.of("start", now - 600, "end", now, "series", series);
    }

    // ---- Web pages ----

    private static Response page(String name) throws IOException {
        String type = name.matches("[a-z-]+\\.[a-z]+") ? CONTENT_TYPES.get(name.substring(name.indexOf('.') + 1)) : null;
        try (InputStream in = type == null ? null : ControlMain.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new HttpError(404, "unknown_path", "There is no such page");
            return new Response(200, in.readAllBytes(), type);
        }
    }
}
