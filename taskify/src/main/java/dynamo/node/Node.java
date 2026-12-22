package dynamo.node;

import dynamo.http.JsonServer;
import dynamo.http.JsonServer.Credentials;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntSupplier;

/** One storage node: connects the parts and runs the background work. All nodes are equal. */
public final class Node {
    /**
     * @param port         port to listen on, or 0 for any free port
     * @param seeds        the starting members; a node outside this list waits until an operator adds it
     * @param otlpEndpoint address of the metrics collector, or null
     */
    public record Settings(String nodeId, int port, Path dataDirectory, int virtualNodes, List<Member> seeds,
            Credentials credentials, ClusterConfig config, String otlpEndpoint, boolean printEvents) {}

    final String id;
    final Settings settings;
    final EventLog events;
    final AuditLog audit;
    final Storage storage;
    final FaultInjection faults = new FaultInjection();
    final Membership membership;
    final FailureDetector detector;
    final PeerClient peers;
    final Telemetry telemetry;
    final Coordinator coordinator;
    final HintedHandoff hintedHandoff;
    final AntiEntropy antiEntropy;
    final RangeTransfer rangeTransfer;
    private final JsonServer server;
    private final ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean running = true;

    public Node(Settings settings) throws IOException {
        this.settings = settings;
        id = settings.nodeId();
        events = new EventLog(id, settings.printEvents());
        Path data = settings.dataDirectory();
        audit = new AuditLog(data.resolve("audit.log"), id);
        storage = new Storage(data, id, events);
        membership = new Membership(id, data.resolve("members.json"), settings.seeds(), settings.config(), events);
        detector = new FailureDetector(membership::config, () -> System.nanoTime() / 1_000_000, events);
        peers = new PeerClient(id, settings.credentials().clusterSecret(), faults, membership::addressOf);
        telemetry = new Telemetry(id, settings.otlpEndpoint());
        coordinator = new Coordinator(id, storage, membership, detector, peers, telemetry, events, tasks);
        hintedHandoff = new HintedHandoff(storage, membership, peers, events);
        antiEntropy = new AntiEntropy(id, storage, membership, detector, peers, telemetry, events);
        rangeTransfer = new RangeTransfer(id, storage, membership, detector, peers, events);
        detector.onRecovery(hintedHandoff::targetRecovered);
        telemetry.gauge("dynamo.stored.keys", () -> storage.keys().size());
        telemetry.gauge("dynamo.pending.hints",
                () -> storage.hintTargets().stream().mapToLong(t -> storage.hintsFor(t).size()).sum());
        telemetry.gauge("dynamo.differing.ranges", antiEntropy::differingRanges);
        server = new JsonServer(settings.port(), settings.credentials());
        new HttpApi(this, server);
    }

    public void start() {
        server.start();
        repeat("heartbeats", () -> membership.config().heartbeatIntervalMs(), this::sendHeartbeats);
        repeat("gossip", () -> membership.config().gossipIntervalMs(), this::gossip);
        repeat("hinted handoff", () -> 250, hintedHandoff::deliverDueHints);
        repeat("range transfer", () -> 1000, rangeTransfer::run);
        repeat("anti-entropy", () -> membership.config().antiEntropyIntervalMs(), antiEntropy::runRound);
        events.info("Started on port " + port() + " with clock name " + storage.actor());
    }

    public int port() {
        return server.port();
    }

    private void repeat(String name, IntSupplier intervalMs, Runnable work) {
        tasks.execute(() -> {
            while (running) {
                try {
                    Thread.sleep(intervalMs.getAsInt());
                    work.run();
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    if (running) events.warn("Problem in " + name + ": " + e);
                }
            }
        });
    }

    private void sendHeartbeats() {
        for (Member member : membership.view().members().values()) {
            String peer = member.nodeId();
            if (peer.equals(id)) continue;
            if (member.status() == Member.Status.REMOVED) {
                detector.forget(peer);
                continue;
            }
            tasks.execute(() -> {
                long start = System.nanoTime();
                try {
                    int timeout = Math.max(1000, 2 * membership.config().slowReplyMs());
                    peers.call(peer, "/internal/heartbeat", Map.of(), Map.class, timeout);
                    detector.heartbeatAnswered(peer, (System.nanoTime() - start) / 1_000_000);
                } catch (IOException e) {
                    detector.heartbeatMissed(peer);
                }
            });
        }
    }

    private void gossip() {
        String peer = membership.randomPeer();
        if (peer == null) return;
        try {
            membership.merge(peers.call(peer, "/internal/gossip", gossipMessage(), Membership.Gossip.class, 1000));
        } catch (IOException e) {
            // Another peer will be picked next time.
        }
    }

    Membership.Gossip gossipMessage() {
        Map<String, String> states = new HashMap<>();
        detector.all().forEach((peer, health) -> states.put(peer, health.state().name()));
        membership.healthViews().put(id, new Membership.HealthView(System.currentTimeMillis(), states));
        return membership.message();
    }

    /** Stops at once without finishing anything, like a crash. Acknowledged writes are already on disk. */
    public void stop() throws IOException {
        running = false;
        server.stop();
        tasks.shutdownNow();
        peers.close();
        storage.close();
        telemetry.close();
    }
}
