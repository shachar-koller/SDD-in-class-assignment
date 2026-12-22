package dynamo.client;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.core.Json;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reads and writes through any node, and automatically retries on the others.
 *
 * <p>Every retry of a request carries the same request ID, so a write is not applied twice.
 */
public final class DynamoClient implements AutoCloseable {
    private static final int ATTEMPT_TIMEOUT_MS = 1400;
    private static final long AVOID_FAILED_NODE_MS = 2000;

    public enum Status { OK, NOT_FOUND, INSUFFICIENT_REPLICAS, OUTCOME_UNKNOWN, INVALID, UNREACHABLE }

    /**
     * The final answer after any retries.
     *
     * @param values   the value of each current version; also filled in for a read that reached too few replicas
     * @param body     the full JSON answer, or null if no node answered
     */
    public record Result(Status status, List<byte[]> values, String context, JsonNode body, int attempts) {
        public boolean ok() {
            return status == Status.OK;
        }

        public String message() {
            return body == null ? "No node could be reached" : body.path("message").asText("");
        }
    }

    private record Outcome(String operation, boolean success, int attempts, double durationMs) {}

    private final List<String> nodes;
    private final int timeoutMs;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(500)).build();
    private final AtomicInteger next = new AtomicInteger();
    private final Map<String, Long> avoidUntil = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<Outcome> outcomes = new LinkedBlockingQueue<>(100_000);
    private final Thread reporter;
    private volatile boolean open = true;

    /** @param nodes base addresses such as {@code http://localhost:8081}; the first is tried first */
    public DynamoClient(List<String> nodes, int timeoutMs) {
        if (nodes.isEmpty()) throw new IllegalArgumentException("At least one node address is needed");
        this.nodes = List.copyOf(nodes);
        this.timeoutMs = timeoutMs;
        reporter = Thread.ofVirtual().start(this::reportLoop);
    }

    /** Starts each new request at the next node, to spread the load. */
    public void spreadLoad() {
        next.incrementAndGet();
    }

    public Result get(String key) {
        return send("get", key, null);
    }

    /** @param context the context from the get this write is based on, or null */
    public Result put(String key, byte[] value, String context) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("value", value);
        body.put("context", context);
        return send("put", key, Json.bytes(body));
    }

    private Result send(String operation, String key, byte[] body) {
        String requestId = UUID.randomUUID().toString();
        String path = "/kv/" + URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20");
        long start = System.nanoTime();
        long deadline = start + timeoutMs * 1_000_000L;
        int first = next.get();
        Result best = new Result(Status.UNREACHABLE, List.of(), null, null, 0);
        int attempts = 0;
        int tooFewReplicas = 0;

        while (true) {
            long leftMs = (deadline - System.nanoTime()) / 1_000_000;
            if (leftMs <= 0) break;
            String node = pick(first, attempts);
            attempts++;
            Result result = attempt(node, path, requestId, body, attempts, (int) Math.min(leftMs, ATTEMPT_TIMEOUT_MS));
            if (result == null) {
                avoidUntil.put(node, System.nanoTime() + AVOID_FAILED_NODE_MS * 1_000_000);
                // The request may have been carried out before the connection broke.
                if (body != null && best.status() == Status.UNREACHABLE) {
                    best = new Result(Status.OUTCOME_UNKNOWN, List.of(), null, null, attempts);
                }
            } else {
                best = better(best, result);
                if (result.status() == Status.OK || result.status() == Status.NOT_FOUND || result.status() == Status.INVALID) break;
                // If every node says too few replicas can be reached, waiting a moment longer will not help.
                if (result.status() == Status.INSUFFICIENT_REPLICAS && ++tooFewReplicas >= nodes.size()) break;
            }
            if (attempts % nodes.size() == 0) pause(50);
        }
        Result last = new Result(best.status(), best.values(), best.context(), best.body(), attempts);
        boolean success = last.ok() || last.status() == Status.NOT_FOUND;
        if (last.status() != Status.INVALID) {
            outcomes.offer(new Outcome(operation, success, attempts, (System.nanoTime() - start) / 1e6));
        }
        return last;
    }

    /** Prefers nodes that have not just failed. */
    private String pick(int first, int attempt) {
        List<String> order = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) order.add(nodes.get(Math.floorMod(first + i, nodes.size())));
        long now = System.nanoTime();
        List<String> healthy = order.stream().filter(n -> avoidUntil.getOrDefault(n, now) - now <= 0).toList();
        List<String> choices = healthy.isEmpty() ? order : healthy;
        return choices.get(attempt % choices.size());
    }

    /** Keeps the most useful answer: a clear result first, then the one with the most versions. */
    private static Result better(Result old, Result now) {
        if (now.status() == Status.OK || now.status() == Status.NOT_FOUND || now.status() == Status.INVALID) return now;
        // Once a write may have been stored, a later refusal does not make its outcome certain.
        if (old.status() == Status.OUTCOME_UNKNOWN) return old.body() == null && now.status() == old.status() ? now : old;
        if (now.status() == Status.OUTCOME_UNKNOWN) return now;
        return old.body() == null || now.values().size() > old.values().size() ? now : old;
    }

    private Result attempt(String node, String path, String requestId, byte[] body, int attempt, int timeout) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node + path))
                .timeout(Duration.ofMillis(timeout))
                .header("X-Request-Id", requestId)
                .header("X-Attempt", String.valueOf(attempt));
        if (body == null) request.GET();
        else request.PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            JsonNode json = Json.MAPPER.readTree(response.body());
            Status status = switch (response.statusCode()) {
                case 200 -> Status.OK;
                case 404 -> Status.NOT_FOUND;
                case 503 -> Status.INSUFFICIENT_REPLICAS;
                case 504 -> Status.OUTCOME_UNKNOWN;
                case 400, 413 -> Status.INVALID;
                default -> null;
            };
            if (status == null) return null;
            List<byte[]> values = new ArrayList<>();
            for (JsonNode version : json.path("versions")) values.add(version.path("value").binaryValue());
            return new Result(status, values, json.path("context").asText(null), json, attempt);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void pause(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- Reporting final outcomes for the metrics tab ----

    private void reportLoop() {
        while (open) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            report();
        }
    }

    private synchronized void report() {
        List<Outcome> batch = new ArrayList<>();
        outcomes.drainTo(batch, 5000);
        if (batch.isEmpty()) return;
        HttpRequest request = HttpRequest.newBuilder(URI.create(pick(next.get(), 0) + "/client-outcomes"))
                .timeout(Duration.ofMillis(1000)).POST(HttpRequest.BodyPublishers.ofByteArray(Json.bytes(batch))).build();
        try {
            http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (IOException e) {
            // Metrics are optional, so a lost report is not an error.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        open = false;
        reporter.interrupt();
        report();
        http.shutdownNow();
    }
}
