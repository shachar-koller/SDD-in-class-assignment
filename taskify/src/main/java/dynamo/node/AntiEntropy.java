package dynamo.node;

import dynamo.core.MerkleTree;
import dynamo.core.Ring;
import dynamo.core.Version;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finds and repairs differences between replicas in the background (Dynamo paper, section 4.7).
 *
 * <p>Each round picks the next peer and compares one Merkle tree for every key range both nodes hold.
 * Only the buckets that differ are looked at, and only the keys that differ are sent.
 */
public final class AntiEntropy {
    /** First message: {@code roots} by range. Second message: the {@code buckets} that differ, by range. */
    public record MerkleRequest(String ringId, Map<String, String> roots, Map<String, List<Integer>> buckets) {}

    /** Answers with full trees for ranges that differ, or with key hashes for the requested buckets. */
    public record MerkleReply(boolean sameRing, Map<String, List<String>> trees, Map<String, String> keyHashes) {}

    private static final List<String> EMPTY_TREE = new MerkleTree().hashes();

    private final String self;
    private final Storage storage;
    private final Membership membership;
    private final FailureDetector detector;
    private final PeerClient peers;
    private final Telemetry telemetry;
    private final EventLog events;
    private final Map<String, Integer> differences = new ConcurrentHashMap<>();
    private int turn;

    public AntiEntropy(String self, Storage storage, Membership membership, FailureDetector detector, PeerClient peers,
            Telemetry telemetry, EventLog events) {
        this.self = self;
        this.storage = storage;
        this.membership = membership;
        this.detector = detector;
        this.peers = peers;
        this.telemetry = telemetry;
        this.events = events;
    }

    /** Key ranges that differed in the latest comparison with each reachable peer. */
    public int differingRanges() {
        return differences.entrySet().stream().filter(e -> detector.isReachable(e.getKey()))
                .mapToInt(Map.Entry::getValue).sum();
    }

    public void runRound() {
        List<String> nodes = membership.view().members().values().stream()
                .filter(Member::isServing).map(Member::nodeId).sorted().toList();
        differences.keySet().retainAll(nodes);
        if (!nodes.contains(self)) return;
        List<String> others = nodes.stream().filter(n -> !n.equals(self) && detector.isReachable(n)).toList();
        if (others.isEmpty()) return;
        String peer = others.get(Math.floorMod(turn++, others.size()));
        try {
            compareWith(peer);
        } catch (IOException e) {
            // The peer became unreachable. It gets another turn later.
        }
    }

    private void compareWith(String peer) throws IOException {
        String ringId = ringId();
        Map<String, MerkleTree> mine = trees(peer);
        Map<String, String> roots = new HashMap<>();
        mine.forEach((range, tree) -> roots.put(range, tree.root()));
        MerkleReply reply = ask(peer, new MerkleRequest(ringId, roots, null));
        if (!reply.sameRing()) return; // Gossip has not caught up yet.
        differences.put(peer, reply.trees().size());
        if (reply.trees().isEmpty()) return;

        Map<String, List<Integer>> buckets = new HashMap<>();
        Map<String, String> myHashes = new HashMap<>();
        reply.trees().forEach((range, theirs) -> {
            MerkleTree tree = mine.getOrDefault(range, new MerkleTree());
            List<Integer> differing = MerkleTree.differingBuckets(tree.hashes(), theirs);
            buckets.put(range, differing);
            differing.forEach(b -> myHashes.putAll(tree.keysIn(b)));
        });
        Map<String, String> theirHashes = ask(peer, new MerkleRequest(ringId, null, buckets)).keyHashes();

        Set<String> keys = new TreeSet<>(myHashes.keySet());
        keys.addAll(theirHashes.keySet());
        keys.removeIf(key -> myHashes.getOrDefault(key, "").equals(theirHashes.getOrDefault(key, "")));
        for (List<String> batch : Batches.of(keys, key -> Batches.size(storage.get(key)))) {
            Map<String, List<Version>> send = new HashMap<>();
            for (String key : batch) {
                List<Version> versions = storage.get(key);
                if (!versions.isEmpty()) send.put(key, versions);
            }
            List<String> want = batch.stream().filter(theirHashes::containsKey).toList();
            TransferReply received = peers.call(peer, "/internal/transfer", TransferRequest.swap(send, want),
                    TransferReply.class, 5000);
            storage.applyAll(received.records());
        }
        if (!keys.isEmpty()) {
            telemetry.repaired("anti_entropy", keys.size());
            events.info("Anti-entropy brought " + keys.size() + " keys in line with " + peer);
        }
    }

    private MerkleReply ask(String peer, MerkleRequest request) throws IOException {
        return peers.call(peer, "/internal/merkle", request, MerkleReply.class, 5000);
    }

    /** Answers a peer's comparison request. */
    public MerkleReply answer(String peer, MerkleRequest request) {
        if (!ringId().equals(request.ringId())) return new MerkleReply(false, Map.of(), Map.of());
        Map<String, MerkleTree> mine = trees(peer);
        Map<String, List<String>> differing = new HashMap<>();
        Map<String, String> keyHashes = new HashMap<>();
        if (request.roots() != null) {
            Set<String> ranges = new HashSet<>(mine.keySet());
            ranges.addAll(request.roots().keySet());
            for (String range : ranges) {
                List<String> hashes = mine.containsKey(range) ? mine.get(range).hashes() : EMPTY_TREE;
                if (!hashes.get(0).equals(request.roots().getOrDefault(range, EMPTY_TREE.get(0)))) differing.put(range, hashes);
            }
        }
        if (request.buckets() != null) {
            request.buckets().forEach((range, buckets) -> {
                MerkleTree tree = mine.get(range);
                if (tree != null) buckets.forEach(b -> keyHashes.putAll(tree.keysIn(b)));
            });
        }
        return new MerkleReply(true, differing, keyHashes);
    }

    /** One tree for each non-empty key range that this node and the peer both hold. */
    private Map<String, MerkleTree> trees(String peer) {
        Ring ring = membership.view().ring();
        int n = membership.config().n();
        Map<String, MerkleTree> trees = new HashMap<>();
        for (String key : new ArrayList<>(storage.keys())) {
            BigInteger range = ring.rangeOf(key);
            List<String> owners = ring.nodesForRange(range, n);
            if (owners.contains(self) && owners.contains(peer)) {
                trees.computeIfAbsent(range.toString(16), r -> new MerkleTree()).add(key, storage.hashOf(key));
            }
        }
        return trees;
    }

    /** Two nodes can only compare ranges if they agree on who owns what. */
    private String ringId() {
        List<String> nodes = membership.view().members().values().stream().filter(Member::isServing)
                .map(m -> m.nodeId() + "/" + m.virtualNodes()).sorted().toList();
        return nodes + "/" + membership.config().n();
    }
}
