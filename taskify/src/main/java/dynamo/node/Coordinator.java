package dynamo.node;

import dynamo.core.Json;
import dynamo.core.VectorClock;
import dynamo.core.VectorClock.Dot;
import dynamo.core.Version;
import dynamo.http.JsonServer.HttpError;
import dynamo.http.JsonServer.Response;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Handles gets and puts (Dynamo paper, sections 4.5, 4.6 and 5).
 *
 * <p>The node that receives a request passes it to one of the key's home nodes, which coordinates it.
 * The coordinator contacts the first N healthy nodes and answers after R or W replies. When a home node
 * cannot be reached, the next healthy node on the ring stands in for it (a "sloppy quorum").
 */
public final class Coordinator {
    public static final int MAX_KEY_LENGTH = 256;
    public static final int MAX_VALUE_BYTES = 1024 * 1024;

    /** A client request as passed between nodes. {@code value} is null for a get. */
    public record ClientRequest(String key, byte[] value, String context, String requestId, String receivedBy) {
        boolean isPut() {
            return value != null;
        }
    }

    public record ReadRequest(String key) {}

    public record ReadReply(List<Version> versions) {}

    /** @param hintFor the home node this copy is meant for, or null if the receiver is a home node */
    public record WriteRequest(String key, List<Version> versions, String hintFor) {}

    public record HintedWrite(String target, String heldBy) {}

    private record Answer(String node, boolean isHome, List<Version> versions) {
        /** A stand-in that has no copy cannot tell whether the key exists, so its answer does not count. */
        boolean counts() {
            return isHome || !versions.isEmpty();
        }
    }

    private final String self;
    private final Storage storage;
    private final Membership membership;
    private final FailureDetector detector;
    private final PeerClient peers;
    private final Telemetry telemetry;
    private final EventLog events;
    private final ExecutorService tasks;

    public Coordinator(String self, Storage storage, Membership membership, FailureDetector detector, PeerClient peers,
            Telemetry telemetry, EventLog events, ExecutorService tasks) {
        this.self = self;
        this.storage = storage;
        this.membership = membership;
        this.detector = detector;
        this.peers = peers;
        this.telemetry = telemetry;
        this.events = events;
        this.tasks = tasks;
    }

    // ---- Routing ----

    /** Entry point for client requests: coordinates here if this is a home node, otherwise forwards. */
    public Response receive(ClientRequest request) {
        if (request.key().isEmpty() || request.key().length() > MAX_KEY_LENGTH) {
            throw new HttpError(400, "invalid_request", "A key must have 1 to " + MAX_KEY_LENGTH + " characters");
        }
        if (request.isPut() && request.value().length > MAX_VALUE_BYTES) {
            throw new HttpError(400, "invalid_request", "A value can be at most 1 MB");
        }
        decodeContext(request.context());

        long start = System.nanoTime();
        Response response = route(request);
        String operation = request.isPut() ? "put" : "get";
        telemetry.request(operation, response.status(), (System.nanoTime() - start) / 1e9);
        events.request(request.requestId(), operation + " " + request.key() + " -> " + response.status());
        return response;
    }

    private Response route(ClientRequest request) {
        ClusterConfig config = membership.config();
        List<String> home = membership.view().home(request.key(), config.n());
        if (home.contains(self)) return coordinate(request);
        for (String node : home) {
            if (!detector.isReachable(node)) continue;
            try {
                var reply = peers.send(node, "/internal/forward", request, config.requestTimeoutMs() + 200);
                if (reply.status() != 500) return new Response(reply.status(), reply.body());
            } catch (IOException e) {
                // Try the next home node. The request ID stops a write from being applied twice.
            }
        }
        // No home node can be reached, so this node stands in as the coordinator.
        return coordinate(request);
    }

    public Response coordinate(ClientRequest request) {
        return request.isPut() ? put(request) : get(request);
    }

    // ---- Put ----

    private Response put(ClientRequest request) {
        String key = request.key();
        ClusterConfig config = membership.config();
        Membership.View view = membership.view();
        List<String> home = view.home(key, config.n());
        List<String> walk = view.ring().walk(key);
        boolean selfIsHome = home.contains(self);

        long reachable = walk.stream().filter(this::isReachable).count();
        if (reachable < config.w()) {
            return failure(503, "insufficient_replicas", "Only " + reachable + " nodes can be reached and W is "
                    + config.w() + ". Nothing was stored.", reachable, config.w());
        }

        VectorClock context = decodeContext(request.context()).truncate(config.clockLimit());
        Quorum acks = new Quorum(config.w());
        List<Version> versions;
        if (selfIsHome) {
            // Saving here first, then sending everything this node has for the key, means that a replica
            // holding a version from this node also holds every earlier one it did not replace.
            versions = storage.write(key, request.value(), context, request.requestId()).versions();
            acks.add(self);
        } else {
            // A stand-in may not know this node's earlier versions, so it signs with a one-off name.
            Dot dot = new Dot(self + "~" + UUID.randomUUID().toString().substring(0, 8), 1);
            versions = List.of(Version.create(request.value(), context, dot, request.requestId(), System.currentTimeMillis()));
        }

        Queue<String> standIns = standIns(walk, home);
        Set<HintedWrite> hinted = java.util.Collections.synchronizedSet(new LinkedHashSet<>());
        List<String> others = home.stream().filter(n -> !n.equals(self)).toList();
        CountDownLatch running = new CountDownLatch(others.size());
        for (String node : others) {
            tasks.execute(() -> {
                try {
                    replicate(key, versions, node, selfIsHome, standIns, hinted, acks, config);
                } finally {
                    running.countDown();
                    if (running.getCount() == 0) acks.finished();
                }
            });
        }
        if (others.isEmpty()) acks.finished();
        // Nodes that are about to take over this key get a copy too, without counting towards W.
        for (String node : view.pendingOwners(key, config.n())) {
            tasks.execute(() -> write(node, new WriteRequest(key, versions, null), config));
        }

        if (!acks.await(config.requestTimeoutMs())) {
            return failure(504, "outcome_unknown", "Only " + acks.nodes().size() + " of W=" + config.w()
                    + " copies were confirmed in time. The write may still take effect.", acks.nodes().size(), config.w());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("context", encodeContext(Version.combinedContext(versions)));
        body.put("servedBy", servedBy(request, acks.nodes()));
        synchronized (hinted) {
            body.put("hintedFor", List.copyOf(hinted));
        }
        return new Response(200, body);
    }

    /** Stores one copy at a home node, or as a hint at the next healthy node if that fails. */
    private void replicate(String key, List<Version> versions, String homeNode, boolean selfIsHome,
            Queue<String> standIns, Set<HintedWrite> hinted, Quorum acks, ClusterConfig config) {
        if (detector.isReachable(homeNode) && write(homeNode, new WriteRequest(key, versions, null), config)) {
            acks.add(homeNode);
            return;
        }
        for (String standIn; (standIn = standIns.poll()) != null; ) {
            HintedWrite hint = new HintedWrite(homeNode, standIn);
            hinted.add(hint);
            if (write(standIn, new WriteRequest(key, versions, homeNode), config)) {
                acks.add(standIn);
                return;
            }
            hinted.remove(hint);
        }
        // No other node is left. This node already has a copy, but it can still remember to deliver it.
        if (selfIsHome) {
            storage.addHint(homeNode, key, versions);
            hinted.add(new HintedWrite(homeNode, self));
        }
    }

    private boolean write(String node, WriteRequest request, ClusterConfig config) {
        try {
            if (node.equals(self)) applyWrite(request);
            else peers.call(node, "/internal/write", request, Map.class, config.replicaTimeoutMs());
            return true;
        } catch (IOException | java.io.UncheckedIOException e) {
            return false;
        }
    }

    /** Stores a copy sent by a coordinator. */
    public void applyWrite(WriteRequest request) {
        if (request.hintFor() == null) storage.apply(request.key(), request.versions());
        else storage.addHint(request.hintFor(), request.key(), request.versions());
    }

    // ---- Get ----

    private Response get(ClientRequest request) {
        String key = request.key();
        ClusterConfig config = membership.config();
        Membership.View view = membership.view();
        List<String> home = view.home(key, config.n());
        Queue<String> standIns = standIns(view.ring().walk(key), home);

        List<Answer> answers = java.util.Collections.synchronizedList(new ArrayList<>());
        Quorum quorum = new Quorum(config.r());
        CountDownLatch running = new CountDownLatch(home.size());
        for (String node : home) {
            tasks.execute(() -> {
                try {
                    Answer answer = detector.isReachable(node) ? read(node, key, true, config) : null;
                    for (String standIn; answer == null && (standIn = standIns.poll()) != null; ) {
                        answer = read(standIn, key, false, config);
                    }
                    if (answer != null) {
                        answers.add(answer);
                        if (answer.counts()) quorum.add(answer.node());
                    }
                } finally {
                    running.countDown();
                    if (running.getCount() == 0) quorum.finished();
                }
            });
        }
        boolean enough = quorum.await(config.requestTimeoutMs());

        List<Answer> soFar;
        synchronized (answers) {
            soFar = List.copyOf(answers);
        }
        List<Version> versions = reconcile(soFar);
        tasks.execute(() -> repair(key, answers, running, config));

        if (versions.size() > 1) {
            telemetry.siblingsReturned();
            events.info(versions.size() + " concurrent versions of " + key + " were returned to a client");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (!enough) {
            int responded = quorum.nodes().size();
            body.put("error", "insufficient_replicas");
            body.put("message", "Only " + responded + " replicas answered and R is " + config.r());
            body.put("responded", responded);
            body.put("required", config.r());
        } else if (versions.isEmpty()) {
            body.put("error", "not_found");
            body.put("message", "This key has never been written");
        }
        body.put("versions", versions.stream().map(Coordinator::describe).toList());
        body.put("context", versions.isEmpty() ? null : encodeContext(Version.combinedContext(versions)));
        body.put("servedBy", servedBy(request, quorum.nodes()));
        return new Response(!enough ? 503 : versions.isEmpty() ? 404 : 200, body);
    }

    private Answer read(String node, String key, boolean isHome, ClusterConfig config) {
        try {
            List<Version> versions = node.equals(self) ? readLocal(key)
                    : peers.call(node, "/internal/read", new ReadRequest(key), ReadReply.class, config.replicaTimeoutMs()).versions();
            return new Answer(node, isHome, versions);
        } catch (IOException e) {
            return null;
        }
    }

    /** This node's own copy, plus anything it holds for other nodes. */
    public List<Version> readLocal(String key) {
        List<Version> all = new ArrayList<>(storage.hintedVersions(key));
        if (all.isEmpty()) return storage.get(key);
        all.addAll(storage.get(key));
        return Version.reconcile(all);
    }

    private static List<Version> reconcile(List<Answer> answers) {
        List<Version> all = new ArrayList<>();
        answers.forEach(a -> all.addAll(a.versions()));
        return Version.reconcile(all);
    }

    /** Read repair: once all replies are in, brings home nodes that returned old data up to date. */
    private void repair(String key, List<Answer> answers, CountDownLatch running, ClusterConfig config) {
        try {
            running.await(config.requestTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return;
        }
        List<Answer> all;
        synchronized (answers) {
            all = List.copyOf(answers);
        }
        List<Version> newest = reconcile(all);
        String expected = Storage.hash(newest);
        for (Answer answer : all) {
            if (!answer.isHome() || Storage.hash(answer.versions()).equals(expected)) continue;
            if (write(answer.node(), new WriteRequest(key, newest, null), config)) {
                telemetry.repaired("read", 1);
                events.info("Read repair updated " + key + " on " + answer.node());
            }
        }
    }

    // ---- Helpers ----

    private boolean isReachable(String node) {
        return node.equals(self) || detector.isReachable(node);
    }

    /** Healthy nodes after the home nodes, in ring order. */
    private Queue<String> standIns(List<String> walk, List<String> home) {
        Queue<String> found = new ConcurrentLinkedQueue<>();
        for (String node : walk.subList(home.size(), walk.size())) if (isReachable(node)) found.add(node);
        return found;
    }

    private Map<String, Object> servedBy(ClientRequest request, Set<String> replicas) {
        Map<String, Object> servedBy = new LinkedHashMap<>();
        servedBy.put("receivedBy", request.receivedBy());
        servedBy.put("coordinator", self);
        servedBy.put("replicas", replicas);
        return servedBy;
    }

    private static Response failure(int status, String code, String message, long responded, int required) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        body.put("responded", responded);
        body.put("required", required);
        return new Response(status, body);
    }

    static Map<String, Object> describe(Version version) {
        Map<String, Long> clock = new LinkedHashMap<>();
        version.clock().entries().forEach((actor, entry) -> clock.put(actor, entry.counter()));
        Map<String, Object> described = new LinkedHashMap<>();
        described.put("value", version.value());
        described.put("clock", clock);
        described.put("requestId", version.requestId());
        described.put("timestamp", java.time.Instant.ofEpochMilli(version.timestamp()).toString());
        return described;
    }

    static String encodeContext(VectorClock clock) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Json.bytes(clock));
    }

    static VectorClock decodeContext(String context) {
        if (context == null || context.isEmpty()) return VectorClock.EMPTY;
        try {
            return Json.read(Base64.getUrlDecoder().decode(context), VectorClock.class);
        } catch (IOException | IllegalArgumentException e) {
            throw new HttpError(400, "invalid_request", "The context did not come from a get or put");
        }
    }

    /** Waits until enough different nodes have answered. */
    private static final class Quorum {
        private final int needed;
        private final Set<String> nodes = new LinkedHashSet<>();
        private final CompletableFuture<Boolean> result = new CompletableFuture<>();

        Quorum(int needed) {
            this.needed = needed;
        }

        synchronized void add(String node) {
            nodes.add(node);
            if (nodes.size() >= needed) result.complete(true);
        }

        /** No more answers will come. */
        void finished() {
            result.complete(false);
        }

        boolean await(int timeoutMs) {
            try {
                return result.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (ExecutionException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        synchronized Set<String> nodes() {
            return new LinkedHashSet<>(nodes);
        }
    }
}
