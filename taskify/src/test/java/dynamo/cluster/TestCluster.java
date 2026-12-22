package dynamo.cluster;

import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.cart.ItemForSale;
import dynamo.client.DynamoClient;
import dynamo.core.Json;
import dynamo.core.Ring;
import dynamo.http.JsonServer;
import dynamo.http.JsonServer.Credentials;
import dynamo.node.ClusterConfig;
import dynamo.node.Member;
import dynamo.node.Node;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;

/** Runs real nodes in this process on free ports, with short intervals, and talks to them over HTTP. */
final class TestCluster implements AutoCloseable {
    static final ItemForSale BOOK = new ItemForSale("book", "Book", 1299, 1);
    static final ItemForSale LAMP = new ItemForSale("lamp", "Lamp", 2999, 1);

    private static final ClusterConfig FAST = new ClusterConfig(
            3, 2, 2, 100, 100, 3, 800, 400, 3, 300, 1000, 1000, 10, 0, "default");
    private static final Credentials CREDENTIALS =
            new Credentials("operator", "secret", "cluster-secret", java.util.Set.of("http://allowed.test"));

    record Reply(int status, JsonNode body) {}

    private final Path directory = Files.createTempDirectory("dynamo-test");
    private final Map<String, Integer> ports = new TreeMap<>();
    private final Map<String, Node> running = new TreeMap<>();
    private final List<Member> seeds = new ArrayList<>();
    private final List<DynamoClient> clients = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    /** Starts {@code members} nodes that form the cluster, and {@code spares} that wait to be added. */
    TestCluster(int members, int spares) throws IOException {
        for (int i = 1; i <= members + spares; i++) {
            try (ServerSocket free = new ServerSocket(0)) {
                ports.put("node" + i, free.getLocalPort());
            }
        }
        for (int i = 1; i <= members; i++) {
            seeds.add(new Member("node" + i, address("node" + i), 32, Member.Status.ACTIVE, 1, 1));
        }
        for (String id : ports.keySet()) start(id);
    }

    TestCluster() throws IOException {
        this(5, 0);
    }

    String address(String id) {
        return "localhost:" + ports.get(id);
    }

    void start(String id) throws IOException {
        Node node = new Node(new Node.Settings(id, ports.get(id), directory.resolve(id), 32, seeds, CREDENTIALS, FAST, null, false));
        node.start();
        running.put(id, node);
    }

    /** Stops nodes without letting them finish anything. */
    void kill(String... ids) throws IOException {
        for (String id : ids) running.remove(id).stop();
    }

    void eraseDisk(String id) throws IOException {
        delete(directory.resolve(id));
    }

    List<String> nodes() {
        return List.copyOf(running.keySet());
    }

    /** The home nodes of a key while the original members are in the ring. */
    List<String> home(String key) {
        return walk(key).subList(0, 3);
    }

    List<String> walk(String key) {
        Map<String, Integer> all = new TreeMap<>();
        seeds.forEach(m -> all.put(m.nodeId(), m.virtualNodes()));
        return new Ring(all).walk(key);
    }

    /** A client that tries the given nodes, or all nodes if none are given. */
    DynamoClient client(String... ids) {
        List<String> targets = (ids.length == 0 ? ports.keySet().stream() : Arrays.stream(ids))
                .map(id -> "http://" + address(id)).toList();
        DynamoClient client = new DynamoClient(targets, 3000);
        clients.add(client);
        return client;
    }

    Reply call(String id, String method, String path, Object body, String... headers) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + address(id) + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(Json.bytes(body)));
        if (headers.length > 0) request.headers(headers);
        try {
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Reply(response.statusCode(), Json.MAPPER.readTree(response.body()));
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    Reply operator(String id, String method, String path, Object body) throws IOException {
        return call(id, method, path, body, "Authorization", JsonServer.basicAuth("operator", "secret"));
    }

    JsonNode status(String id) throws IOException {
        return operator(id, "GET", "/admin/status", null).body();
    }

    String healthSeenBy(String observer, String peer) throws IOException {
        return status(observer).path("health").path(peer).path("state").asText();
    }

    String memberStatus(String observer, String id) throws IOException {
        for (JsonNode m : status(observer).path("members")) if (m.path("nodeId").asText().equals(id)) return m.path("status").asText();
        return "unknown";
    }

    /** What one node has stored for a key as its own copy, as text values. */
    List<String> storedOn(String id, String key) throws IOException {
        List<String> values = new ArrayList<>();
        for (JsonNode v : operator(id, "GET", "/admin/keys/" + encode(key), null).body().path("versions")) {
            values.add(new String(v.path("value").binaryValue(), StandardCharsets.UTF_8));
        }
        values.sort(Comparator.naturalOrder());
        return values;
    }

    int hintsHeld() throws IOException {
        int count = 0;
        for (String id : nodes()) for (JsonNode n : status(id).path("hints")) count += n.asInt();
        return count;
    }

    int hintsHeldBy(String holder, String target) throws IOException {
        return status(holder).path("hints").path(target).asInt();
    }

    void partition(List<String> left, List<String> right) throws IOException {
        for (String id : left) operator(id, "PUT", "/admin/faults/partition", Map.of("blockedPeers", right));
        for (String id : right) operator(id, "PUT", "/admin/faults/partition", Map.of("blockedPeers", left));
    }

    void heal() throws IOException {
        for (String id : nodes()) operator(id, "PUT", "/admin/faults/partition", Map.of("blockedPeers", List.of()));
    }

    /** Waits until every running node sees the peer in the given state. */
    void awaitHealth(String peer, String state) throws Exception {
        await(10, peer + " is seen as " + state + " by all", () -> {
            for (String id : nodes()) if (!id.equals(peer) && !healthSeenBy(id, peer).equals(state)) return false;
            return true;
        });
    }

    static void await(int seconds, String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (!condition.call()) {
            if (System.nanoTime() > deadline) fail("Not true within " + seconds + " s: " + what);
            Thread.sleep(50);
        }
    }

    static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static void delete(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    @Override
    public void close() throws IOException {
        clients.forEach(DynamoClient::close);
        for (String id : nodes()) kill(id);
        delete(directory);
    }
}
