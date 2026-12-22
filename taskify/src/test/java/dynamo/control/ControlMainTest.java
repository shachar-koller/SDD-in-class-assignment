package dynamo.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.core.Json;
import dynamo.http.JsonServer;
import dynamo.http.JsonServer.Access;
import dynamo.http.JsonServer.Credentials;
import dynamo.http.JsonServer.Response;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uses a pretend docker command, and one small server that answers for every node. */
class ControlMainTest {
    private static final Credentials CREDENTIALS = new Credentials("operator", "secret", "cluster", Set.of());

    private static final class FakeDocker implements Docker {
        final Map<String, String> states = new TreeMap<>();
        final List<String> actions = new ArrayList<>();

        @Override public Map<String, String> states() { return new TreeMap<>(states); }
        @Override public void kill(String id) { actions.add("kill " + id); states.put(id, "exited"); }
        @Override public void start(String id) { actions.add("start " + id); states.put(id, "running"); }
    }

    @TempDir
    Path directory;
    private final FakeDocker docker = new FakeDocker();
    private final List<String> nodeCalls = java.util.Collections.synchronizedList(new ArrayList<>());
    private JsonServer nodes;
    private ControlMain control;

    @BeforeEach
    void start() throws IOException {
        for (int i = 1; i <= 5; i++) docker.states.put("node" + i, "running");
        docker.states.put("node6", "created");
        List<Map<String, String>> members = new ArrayList<>();
        for (int i = 1; i <= 5; i++) members.add(Map.of("nodeId", "node" + i, "status", "ACTIVE"));
        nodes = new JsonServer(0, CREDENTIALS);
        nodes.on("GET", "/*/admin/status", Access.OPERATOR, r -> new Response(200,
                Map.of("nodeId", r.path(0), "members", members, "config", Map.of("w", 2))));
        nodes.on("PUT", "/*/admin/faults/partition", Access.OPERATOR, r -> {
            nodeCalls.add(r.path(0) + " " + new String(r.body()));
            return new Response(r.path(0).equals("node5") && docker.states.get("node5").equals("exited") ? 500 : 200, Map.of());
        });
        nodes.on("POST", "/*/admin/members", Access.OPERATOR, r -> {
            nodeCalls.add(new String(r.body()));
            return new Response(202, Map.of("nodeId", "node6"));
        });
        nodes.start();
        control = new ControlMain(new ControlMain.Settings(0, CREDENTIALS, "http://localhost:" + nodes.port() + "/%s",
                "%s:8080", "http://localhost:1", directory.resolve("audit.log")), docker);
        control.start();
    }

    @AfterEach
    void stop() {
        control.stop();
        nodes.stop();
    }

    private HttpResponse<String> send(String method, String path, Object body, boolean login) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + control.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(Json.bytes(body)));
        if (login) request.header("Authorization", JsonServer.basicAuth("operator", "secret"));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int post(String path, Object body) throws Exception {
        return send("POST", path, body, true).statusCode();
    }

    @Test
    void everyActionNeedsALogin() throws Exception {
        for (String path : List.of("/control/nodes/kill", "/control/nodes/add", "/control/nodes/node1/start",
                "/control/partition", "/control/heal")) {
            assertEquals(401, send("POST", path, Map.of("nodeIds", List.of("node1")), false).statusCode(), path);
        }
        assertEquals(401, send("GET", "/control/audit", null, false).statusCode());
        assertEquals(List.of(), docker.actions);
    }

    @Test
    void killsAndStartsOnlyKnownNodes() throws Exception {
        assertEquals(200, post("/control/nodes/kill", Map.of("nodeIds", List.of("node1", "node2"))));
        assertEquals(200, post("/control/nodes/node1/start", Map.of()));
        assertEquals(List.of("kill node1", "kill node2", "start node1"), docker.actions);
        assertEquals(400, post("/control/nodes/kill", Map.of("nodeIds", List.of("node3", "database"))));
        assertEquals(400, post("/control/nodes/kill", Map.of("nodeIds", List.of())));
        assertEquals(400, post("/control/nodes/--help/start", Map.of()));
        assertEquals(3, docker.actions.size(), "Nothing may happen when one name is wrong");
        String audit = send("GET", "/control/audit", null, true).body();
        assertTrue(audit.contains("kill nodes") && audit.contains("failed: There is no node called database"));
    }

    @Test
    void addsTheNextSpareNode() throws Exception {
        assertEquals(202, post("/control/nodes/add", Map.of()));
        assertEquals(List.of("start node6"), docker.actions);
        assertTrue(nodeCalls.get(0).contains("node6:8080"));
        docker.states.remove("node6");
        assertEquals(409, post("/control/nodes/add", Map.of()));
    }

    @Test
    void splitsAndHeals() throws Exception {
        var groups = Map.of("groups", List.of(List.of("node1", "node2"), List.of("node3", "node4", "node5")));
        JsonNode answer = Json.MAPPER.readTree(send("POST", "/control/partition", groups, true).body());
        assertEquals(0, answer.path("warnings").size());
        assertEquals(5, nodeCalls.size());
        assertTrue(nodeCalls.contains("node1 {\"blockedPeers\":[\"node3\",\"node4\",\"node5\"]}"));
        assertEquals(200, post("/control/heal", Map.of()));
        assertTrue(nodeCalls.contains("node1 {\"blockedPeers\":[]}"));
    }

    @Test
    void warnsAboutASideThatCannotWriteAndRefusesBadGroups() throws Exception {
        var uneven = Map.of("groups", List.of(List.of("node1"), List.of("node2", "node3", "node4", "node5")));
        assertTrue(send("POST", "/control/partition", uneven, true).body().contains("cannot accept writes"));
        assertEquals(400, post("/control/partition", Map.of("groups", List.of(List.of("node1"), List.of("node2")))));
        assertEquals(400, post("/control/partition", Map.of("groups", List.of(List.of("node1", "node2"), List.of("node2", "node3", "node4", "node5")))));
        assertEquals(400, post("/control/partition", Map.of()));
    }

    @Test
    void reportsAPartitionThatWasOnlyPartlyApplied() throws Exception {
        docker.states.put("node5", "exited");
        var groups = Map.of("groups", List.of(List.of("node1", "node2"), List.of("node3", "node4", "node5")));
        var response = send("POST", "/control/partition", groups, true);
        assertEquals(207, response.statusCode());
        assertTrue(response.body().contains("node5"));
    }

    @Test
    void servesPagesButNothingElseAndSurvivesMissingMetrics() throws Exception {
        assertEquals(200, send("GET", "/products.json", null, false).statusCode());
        assertEquals(404, send("GET", "/..%2Fdynamo", null, false).statusCode());
        assertEquals(503, send("GET", "/control/metrics", null, true).statusCode());
    }
}
