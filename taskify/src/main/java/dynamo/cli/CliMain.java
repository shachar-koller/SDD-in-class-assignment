package dynamo.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dynamo.cart.CartRepresentation;
import dynamo.cart.CartService;
import dynamo.cart.CartService.CartException;
import dynamo.cart.CartService.CartResult;
import dynamo.cart.ItemForSale;
import dynamo.client.DynamoClient;
import dynamo.client.DynamoClient.Result;
import dynamo.core.Json;
import dynamo.http.JsonServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The command line client. It uses the same HTTP API as the web console. */
public final class CliMain {
    private static final String USAGE = """
            Data:      get <key> | put <key> <text> [--context <context>]
            Cart:      cart show <shopper> | cart add <shopper> <itemId> [--qty <n>] | cart remove <shopper> <itemId>
            Look:      status | ring | key <key> | logs [--node <nodeId>] | audit | config show
            Settings:  config set [--n <n>] [--r <r>] [--w <w>] [--gossip-ms <ms>] [--heartbeat-ms <ms>]
                                  [--set <setting>=<value>]
            Nodes:     node add | node remove <nodeId> | node kill <nodeId>... | node start <nodeId>
            Failures:  partition <node,node> <node,node,node> | heal | corrupt <key> --node <nodeId>
                       | hints clear <nodeId>
            Speed:     loadtest [--rps 1000] [--seconds 60] [--reads 80] [--value-bytes 4096] [--availability-only]

            Add --node <nodeId> to data and cart commands to choose the first node to try,
            or --only <nodeId> to use no other node.
            Add --json to print the API's own answer.
            """;

    private static final int FAILED = 1;
    private static final int WRONG_USAGE = 2;
    private static final int NOT_FOUND = 3;
    private static final int OUTCOME_UNKNOWN = 4;
    private static final int LOGIN_REJECTED = 5;

    /** Ends the command with a message and an exit code. */
    private static final class Stop extends RuntimeException {
        final int code;

        Stop(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final Map<String, String> options = new HashMap<>();
    private final Deque<String> words = new ArrayDeque<>();
    private final List<String> settings = new ArrayList<>();
    private final Map<String, String> nodes = new TreeMap<>();
    private final String control = env("DYNAMO_CONTROL", "http://localhost:8090");
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1)).build();

    public static void main(String[] args) {
        int code;
        try {
            code = new CliMain(args).run();
        } catch (Stop e) {
            System.err.println(e.getMessage());
            code = e.code;
        } catch (CartException e) {
            System.err.println(e.getMessage());
            code = codeFor(e.result);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            code = WRONG_USAGE;
        } catch (Exception e) {
            System.err.println("Failed: " + (e.getMessage() == null ? e : e.getMessage()));
            code = FAILED;
        }
        System.exit(code);
    }

    private CliMain(String[] args) {
        for (int i = 0; i < args.length; i++) {
            String word = args[i];
            if (word.equals("--json") || word.equals("--availability-only")) {
                options.put(word, "true");
            } else if (word.startsWith("--")) {
                if (++i == args.length) throw new IllegalArgumentException(word + " needs a value");
                if (word.equals("--set")) settings.add(args[i]);
                else options.put(word, args[i]);
            } else {
                words.add(word);
            }
        }
        // Node numbers follow the order of the addresses, unless they are given as node1=address.
        int number = 1;
        String defaults = "%1,%2,%3,%4,%5".replace("%", "http://localhost:" + env("NODE_PORT_PREFIX", "808"));
        for (String entry : env("DYNAMO_NODES", defaults).split(",")) {
            String[] parts = entry.trim().split("=", 2);
            nodes.put(parts.length == 2 ? parts[0] : "node" + number, parts[parts.length - 1]);
            number++;
        }
    }

    private int run() throws Exception {
        String command = words.isEmpty() ? "help" : words.poll();
        return switch (command) {
            case "help" -> {
                System.out.print(USAGE);
                yield 0;
            }
            case "get" -> get(word("key"));
            case "put" -> put(word("key"), word("text"));
            case "cart" -> cart(word("cart command"));
            case "status" -> status();
            case "ring" -> ring();
            case "key" -> key(word("key"));
            case "logs" -> logs();
            case "audit" -> audit();
            case "config" -> config(word("config command"));
            case "node" -> node(word("node command"));
            case "partition" -> partition(word("first group"), word("second group"));
            case "heal" -> show(call("POST", control + "/control/heal", Map.of()), "The partition is healed.");
            case "corrupt" -> show(call("POST", address(option("--node", null)) + "/admin/faults/corrupt",
                    Map.of("key", word("key"))), "The copy is damaged. Read the key to see it repaired.");
            case "hints" -> clearHints(word("hints command"), word("node ID"));
            case "loadtest" -> loadTest();
            default -> throw new IllegalArgumentException("Unknown command: " + command + "\n\n" + USAGE);
        };
    }

    // ---- Data ----

    private DynamoClient client() {
        List<String> order = new ArrayList<>(nodes.values());
        if (options.containsKey("--node")) {
            String first = address(options.get("--node"));
            order.remove(first);
            order.add(0, first);
        }
        // For a client on one side of a partition, which cannot turn to the other side.
        if (options.containsKey("--only")) order = List.of(address(options.get("--only")));
        return new DynamoClient(order, Integer.parseInt(env("DYNAMO_TIMEOUT_MS", "3000")));
    }

    private int get(String key) {
        try (DynamoClient client = client()) {
            Result result = client.get(key);
            if (json(result.body())) return codeFor(result);
            if (!result.ok()) System.err.println(result.message());
            if (result.values().size() > 1) System.out.println(result.values().size() + " concurrent versions (siblings):");
            for (JsonNode version : body(result).path("versions")) {
                System.out.println(text(version) + "    clock " + version.path("clock"));
            }
            if (result.context() != null) System.out.println("context: " + result.context());
            printServedBy(result);
            return codeFor(result);
        }
    }

    private int put(String key, String text) {
        try (DynamoClient client = client()) {
            Result result = client.put(key, text.getBytes(StandardCharsets.UTF_8), options.get("--context"));
            if (json(result.body())) return codeFor(result);
            if (result.ok()) System.out.println("Stored.");
            else System.err.println(unknownOr(result));
            printServedBy(result);
            return codeFor(result);
        }
    }

    private static String unknownOr(Result result) {
        return result.status() == DynamoClient.Status.OUTCOME_UNKNOWN
                ? "The outcome is unknown: the write may or may not have been stored. " + result.message() : result.message();
    }

    private static int codeFor(Result result) {
        return switch (result.status()) {
            case OK -> 0;
            case NOT_FOUND -> NOT_FOUND;
            case OUTCOME_UNKNOWN -> OUTCOME_UNKNOWN;
            case INVALID -> WRONG_USAGE;
            case INSUFFICIENT_REPLICAS, UNREACHABLE -> FAILED;
        };
    }

    private int cart(String action) throws IOException {
        String shopper = word("shopper");
        try (DynamoClient client = client()) {
            CartService carts = new CartService(client);
            CartResult cart = switch (action) {
                case "show" -> carts.show(shopper);
                case "add" -> carts.add(shopper, product(word("item ID")), Integer.parseInt(option("--qty", "1")));
                case "remove" -> carts.remove(shopper, word("item ID"));
                default -> throw new IllegalArgumentException("Unknown cart command: " + action);
            };
            if (options.containsKey("--json")) {
                json(Json.MAPPER.valueToTree(cart.cart()));
                return 0;
            }
            if (cart.partial()) System.err.println("Too few replicas answered, so older items may be missing until nodes recover.");
            if (cart.merged()) System.out.println("Concurrent versions of this cart were found and merged.");
            if (cart.cart().items().isEmpty()) System.out.println("The cart is empty.");
            for (ItemForSale item : cart.cart().items()) {
                System.out.printf("%3d x %-26s $%.2f%n", item.quantity(), item.name(), item.priceCents() / 100.0);
            }
            printServedBy(cart.result());
            return 0;
        }
    }

    private static ItemForSale product(String id) throws IOException {
        try (InputStream in = CliMain.class.getResourceAsStream("/web/products.json")) {
            List<String> known = new ArrayList<>();
            for (JsonNode p : Json.MAPPER.readTree(in).path("products")) {
                known.add(p.path("id").asText());
                if (p.path("id").asText().equals(id)) {
                    return new ItemForSale(id, p.path("name").asText(), p.path("priceCents").asLong(), 1);
                }
            }
            throw new IllegalArgumentException("Unknown item " + id + ". Choose one of " + known);
        }
    }

    private static JsonNode body(Result result) {
        return result.body() == null ? Json.MAPPER.createObjectNode() : result.body();
    }

    private static String text(JsonNode version) {
        try {
            return new String(version.path("value").binaryValue(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "(unreadable)";
        }
    }

    private static void printServedBy(Result result) {
        JsonNode served = body(result).path("servedBy");
        if (served.isMissingNode()) return;
        System.out.println("received by " + served.path("receivedBy").asText() + ", coordinated by "
                + served.path("coordinator").asText() + ", answered by " + names(served.path("replicas"))
                + (result.attempts() > 1 ? ", after " + result.attempts() + " attempts" : ""));
        for (JsonNode hint : body(result).path("hintedFor")) {
            System.out.println("hint: " + hint.path("heldBy").asText() + " holds this write for " + hint.path("target").asText());
        }
    }

    private static String names(JsonNode list) {
        List<String> names = new ArrayList<>();
        list.forEach(n -> names.add(n.asText()));
        return String.join(", ", names);
    }

    // ---- Looking at the cluster ----

    private int status() throws IOException {
        ArrayNode all = askEveryNode("/admin/status");
        if (json(all)) return 0;
        for (JsonNode s : all) {
            String id = s.path("nodeId").asText();
            if (s.has("problem")) {
                System.out.printf("%-6s not answering%n", id);
                continue;
            }
            String membership = "not a member";
            for (JsonNode m : s.path("members")) if (m.path("nodeId").asText().equals(id)) membership = m.path("status").asText();
            Map<String, String> health = new TreeMap<>();
            s.path("health").fields().forEachRemaining(e -> health.put(e.getKey(), e.getValue().path("state").asText()));
            System.out.printf("%-6s %-12s keys %-6d hints %s  differing ranges %d  sees %s%s%n", id, membership,
                    s.path("keys").asInt(), s.path("hints"), s.path("differingRanges").asInt(), health,
                    s.path("blockedPeers").isEmpty() ? "" : "  cut off from " + names(s.path("blockedPeers")));
        }
        for (JsonNode s : all) {
            if (s.has("problem")) continue;
            JsonNode c = s.path("config");
            System.out.println("N=" + c.path("n") + " R=" + c.path("r") + " W=" + c.path("w"));
            s.path("warnings").forEach(w -> System.err.println("Warning: " + w.asText()));
            break;
        }
        return 0;
    }

    private int ring() throws IOException {
        JsonNode ring = askAnyNode("/admin/ring");
        if (json(ring)) return 0;
        Map<String, Integer> counts = new TreeMap<>();
        ring.path("positions").forEach(owner -> counts.merge(owner.asText(), 1, Integer::sum));
        ring.path("positions").fields().forEachRemaining(e -> System.out.println(e.getKey() + "  " + e.getValue().asText()));
        System.out.println("Positions per node: " + counts);
        return 0;
    }

    private int key(String key) throws IOException {
        ArrayNode all = askEveryNode("/admin/keys/" + encode(key));
        if (json(all)) return 0;
        for (JsonNode k : all) {
            if (k.has("problem")) continue;
            System.out.println("home nodes: " + names(k.path("preferenceList")));
            break;
        }
        for (JsonNode k : all) {
            String id = k.path("nodeId").asText();
            if (k.has("problem")) System.out.println(id + ": not answering");
            for (JsonNode v : k.path("versions")) System.out.println(id + ": clock " + v.path("clock") + "  " + text(v));
            for (JsonNode h : k.path("hints")) {
                System.out.println(id + ": holds a hint for " + h.path("target").asText() + " after " + h.path("attempts") + " failed deliveries");
            }
        }
        return 0;
    }

    private int logs() throws IOException {
        ArrayNode all = Json.MAPPER.createArrayNode();
        if (options.containsKey("--node")) {
            all.add(call("GET", address(options.get("--node")) + "/admin/logs", null));
        } else {
            all = askEveryNode("/admin/logs");
        }
        if (json(all)) return 0;
        List<JsonNode> events = new ArrayList<>();
        all.forEach(node -> node.path("events").forEach(events::add));
        events.sort((a, b) -> a.path("time").asText().compareTo(b.path("time").asText()));
        for (JsonNode e : events) {
            System.out.println(e.path("time").asText() + " " + e.path("nodeId").asText() + " " + e.path("level").asText() + " " + e.path("message").asText());
        }
        return 0;
    }

    private int audit() throws IOException {
        List<JsonNode> entries = new ArrayList<>();
        for (String node : nodes.values()) {
            try {
                call("GET", node + "/admin/audit", null).forEach(entries::add);
            } catch (IOException e) {
                System.err.println(node + " is not answering, so its entries are missing");
            }
        }
        try {
            call("GET", control + "/control/audit", null).forEach(entries::add);
        } catch (IOException e) {
            System.err.println("The control service is not answering, so its entries are missing");
        }
        entries.sort((a, b) -> a.path("time").asText().compareTo(b.path("time").asText()));
        if (json(Json.MAPPER.valueToTree(entries))) return 0;
        for (JsonNode e : entries) {
            System.out.println(e.path("time").asText() + " " + e.path("user").asText() + " " + e.path("action").asText()
                    + " " + e.path("parameters") + " -> " + e.path("result").asText() + " (" + e.path("recordedBy").asText() + ")");
        }
        return 0;
    }

    // ---- Changing the cluster ----

    private int config(String action) throws IOException {
        if (action.equals("show")) {
            JsonNode config = askAnyNode("/admin/status").path("config");
            if (!json(config)) config.fields().forEachRemaining(e -> System.out.println(e.getKey() + " = " + e.getValue().asText()));
            return 0;
        }
        if (!action.equals("set")) throw new IllegalArgumentException("Unknown config command: " + action);
        ObjectNode changes = Json.MAPPER.createObjectNode();
        Map.of("--n", "n", "--r", "r", "--w", "w", "--gossip-ms", "gossipIntervalMs", "--heartbeat-ms", "heartbeatIntervalMs")
                .forEach((option, name) -> {
                    if (options.containsKey(option)) changes.put(name, Integer.parseInt(options.get(option)));
                });
        for (String setting : settings) {
            String[] parts = setting.split("=", 2);
            if (parts.length != 2) throw new IllegalArgumentException("Write --set <setting>=<value>");
            changes.put(parts[0], Integer.parseInt(parts[1]));
        }
        if (changes.isEmpty()) throw new IllegalArgumentException("Give at least one setting to change");
        JsonNode answer = onAnyNode("PUT", "/admin/config", changes);
        answer.path("warnings").forEach(w -> System.err.println("Warning: " + w.asText()));
        return show(answer, "Saved. The change reaches every node within a few seconds.");
    }

    private int node(String action) throws IOException {
        return switch (action) {
            case "add" -> {
                JsonNode added = call("POST", control + "/control/nodes/add", Map.of());
                yield show(added, added.path("nodeId").asText() + " is joining.");
            }
            case "remove" -> {
                String id = word("node ID");
                yield show(onAnyNode("DELETE", "/admin/members/" + encode(id), null), id + " is being removed.");
            }
            case "kill" -> {
                List<String> ids = new ArrayList<>(words);
                if (ids.isEmpty()) throw new IllegalArgumentException("Name at least one node");
                yield show(call("POST", control + "/control/nodes/kill", Map.of("nodeIds", ids)), "Killed " + String.join(", ", ids) + ".");
            }
            case "start" -> {
                String id = word("node ID");
                yield show(call("POST", control + "/control/nodes/" + encode(id) + "/start", Map.of()), "Started " + id + ".");
            }
            default -> throw new IllegalArgumentException("Unknown node command: " + action);
        };
    }

    private int partition(String first, String second) throws IOException {
        JsonNode answer = call("POST", control + "/control/partition",
                Map.of("groups", List.of(List.of(first.split(",")), List.of(second.split(",")))));
        answer.path("warnings").forEach(w -> System.err.println("Warning: " + w.asText()));
        return show(answer, "The cluster is split.");
    }

    private int clearHints(String action, String target) throws IOException {
        if (!action.equals("clear")) throw new IllegalArgumentException("Unknown hints command: " + action);
        int cleared = 0;
        for (String node : nodes.values()) {
            try {
                cleared += call("DELETE", node + "/admin/hints/" + encode(target), null).path("cleared").asInt();
            } catch (IOException e) {
                System.err.println(node + " is not answering");
            }
        }
        System.out.println("Cleared " + cleared + " hints.");
        return 0;
    }

    private int loadTest() throws InterruptedException {
        try (DynamoClient client = client()) {
            return LoadTest.run(client, new LoadTest.Options(
                    Integer.parseInt(option("--rps", "1000")), Integer.parseInt(option("--seconds", "60")),
                    Integer.parseInt(option("--reads", "80")), Integer.parseInt(option("--value-bytes", "4096")),
                    options.containsKey("--availability-only"))) ? 0 : FAILED;
        }
    }

    // ---- Helpers ----

    private String word(String meaning) {
        String word = words.poll();
        if (word == null) throw new IllegalArgumentException("Missing " + meaning + ". Run ./dynamo help.");
        return word;
    }

    private String option(String name, String fallback) {
        String value = options.getOrDefault(name, fallback);
        if (value == null) throw new IllegalArgumentException("Add " + name);
        return value;
    }

    private String address(String nodeId) {
        String address = nodes.get(nodeId);
        // Added nodes follow the port pattern in compose.yml.
        if (address == null && nodeId.matches("node[6-8]")) {
            address = "http://localhost:" + env("NODE_PORT_PREFIX", "808") + nodeId.charAt(4);
        }
        if (address == null) throw new IllegalArgumentException("No address is known for " + nodeId + ". Set DYNAMO_NODES.");
        return address;
    }

    private boolean json(JsonNode answer) {
        if (!options.containsKey("--json")) return false;
        System.out.println(answer == null ? "{}" : answer.toPrettyString());
        return true;
    }

    private int show(JsonNode answer, String message) {
        if (!json(answer)) System.out.println(message);
        return 0;
    }

    private JsonNode askAnyNode(String path) throws IOException {
        return onAnyNode("GET", path, null);
    }

    private JsonNode onAnyNode(String method, String path, Object body) throws IOException {
        IOException last = null;
        for (String node : nodes.values()) {
            try {
                return call(method, node + path, body);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    private ArrayNode askEveryNode(String path) throws IOException {
        Map<String, String> known = new TreeMap<>(nodes);
        for (JsonNode m : askAnyNode("/admin/status").path("members")) {
            String id = m.path("nodeId").asText();
            if (!known.containsKey(id) && id.matches("node[6-8]")) known.put(id, address(id));
        }
        ArrayNode all = Json.MAPPER.createArrayNode();
        known.forEach((id, address) -> {
            try {
                all.add(call("GET", address + path, null));
            } catch (IOException e) {
                all.add(Json.MAPPER.createObjectNode().put("nodeId", id).put("problem", "not answering"));
            }
        });
        return all;
    }

    /** Calls an operator address. A connection problem is an IOException; a refusal ends the command. */
    private JsonNode call(String method, String url, Object body) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Authorization", JsonServer.basicAuth(env("DYNAMO_USER", ""), env("DYNAMO_PASSWORD", "")))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(Json.bytes(body)))
                .build();
        HttpResponse<byte[]> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new IOException("No answer from " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        JsonNode answer;
        try {
            answer = Json.MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new IOException("Something other than this project is answering on " + url);
        }
        if (response.statusCode() == 401) {
            throw new Stop(LOGIN_REJECTED, "Login rejected. Check DYNAMO_USER and DYNAMO_PASSWORD in .env.");
        }
        if (response.statusCode() == 207) {
            throw new Stop(FAILED, "Only partly done. These nodes failed: " + answer.path("failed"));
        }
        if (response.statusCode() >= 300) throw new Stop(FAILED, answer.path("message").asText("Error " + response.statusCode()));
        return answer;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
