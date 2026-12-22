package dynamo.node;

import dynamo.core.Json;
import dynamo.core.Ring;
import dynamo.node.Member.Status;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * This node's view of the cluster, spread by gossip (Dynamo paper, section 4.8).
 *
 * <p>Every second each node swaps its table with one random peer and both keep the newer entry for each
 * member. Joining and leaving are explicit operator actions; a node that merely stops answering stays
 * a member. Cluster settings travel the same way.
 */
public final class Membership {
    /** What one node currently thinks about the health of the others. Only shown to operators. */
    public record HealthView(long time, Map<String, String> states) {}

    public record Gossip(List<Member> members, ClusterConfig config, Map<String, HealthView> healthViews) {}

    /**
     * An unchanging snapshot of the table and its rings.
     *
     * @param ring   nodes that serve requests now
     * @param future the ring once the running join or removal has finished
     */
    public record View(Map<String, Member> members, Ring ring, Ring future) {
        public List<String> home(String key, int n) {
            return ring.preferenceList(key, n);
        }

        /** Nodes that will own this key soon, and so must already receive its new writes. */
        public List<String> pendingOwners(String key, int n) {
            List<String> pending = new ArrayList<>(future.preferenceList(key, n));
            pending.removeAll(ring.preferenceList(key, n));
            return pending;
        }

        public Status statusOf(String nodeId) {
            Member member = members.get(nodeId);
            return member == null ? null : member.status();
        }

        public boolean changeInProgress() {
            return members.values().stream().anyMatch(m -> m.status() == Status.JOINING || m.status() == Status.LEAVING);
        }

        public int activeCount() {
            return (int) members.values().stream().filter(m -> m.status() == Status.ACTIVE).count();
        }
    }

    private record Saved(List<Member> members, ClusterConfig config) {}

    private final String self;
    private final Path file;
    private final EventLog events;
    private final Map<String, HealthView> healthViews = new ConcurrentHashMap<>();
    private volatile View view;
    private volatile ClusterConfig config;

    /** @param seeds members to start from when nothing was saved earlier */
    public Membership(String self, Path file, Collection<Member> seeds, ClusterConfig initialConfig, EventLog events)
            throws IOException {
        this.self = self;
        this.file = file;
        this.events = events;
        Saved saved = file != null && Files.exists(file)
                ? Json.read(Files.readAllBytes(file), Saved.class) : new Saved(List.copyOf(seeds), initialConfig);
        config = saved.config();
        Map<String, Member> members = new TreeMap<>();
        for (Member m : saved.members()) members.put(m.nodeId(), m);
        view = viewOf(members);
    }

    public View view() {
        return view;
    }

    public ClusterConfig config() {
        return config;
    }

    public Map<String, HealthView> healthViews() {
        return healthViews;
    }

    public String addressOf(String nodeId) {
        Member member = view.members().get(nodeId);
        return member == null ? null : member.address();
    }

    private static View viewOf(Map<String, Member> members) {
        return new View(Map.copyOf(members), ring(members, Member::isServing),
                ring(members, m -> m.status() == Status.ACTIVE || m.status() == Status.JOINING));
    }

    private static Ring ring(Map<String, Member> members, Predicate<Member> included) {
        Map<String, Integer> nodes = new HashMap<>();
        members.values().stream().filter(included).forEach(m -> nodes.put(m.nodeId(), m.virtualNodes()));
        return new Ring(nodes);
    }

    // ---- Gossip ----

    public Gossip message() {
        return new Gossip(List.copyOf(view.members().values()), config, Map.copyOf(healthViews));
    }

    /** Keeps the newer entry for each member, and the newer settings. */
    public synchronized void merge(Gossip incoming) {
        Map<String, Member> members = new TreeMap<>(view.members());
        boolean changed = false;
        for (Member m : incoming.members()) {
            Member known = members.get(m.nodeId());
            if (m.isNewerThan(known)) {
                members.put(m.nodeId(), m);
                changed = true;
                events.info("Learned by gossip that " + m.nodeId() + " is " + m.status());
            }
        }
        if (incoming.config().isNewerThan(config)) {
            config = incoming.config();
            changed = true;
            events.info("Learned settings version " + config.version() + " by gossip: N=" + config.n()
                    + " R=" + config.r() + " W=" + config.w());
        }
        incoming.healthViews().forEach((node, seen) -> {
            if (!node.equals(self)) healthViews.merge(node, seen, (a, b) -> a.time() >= b.time() ? a : b);
        });
        if (changed) update(members);
    }

    /** A random peer to gossip with, or null if there is none. */
    public String randomPeer() {
        List<String> peers = view.members().values().stream()
                .filter(m -> m.status() != Status.REMOVED && !m.nodeId().equals(self)).map(Member::nodeId).toList();
        return peers.isEmpty() ? null : peers.get(ThreadLocalRandom.current().nextInt(peers.size()));
    }

    // ---- Operator actions ----

    public synchronized Member add(String nodeId, String address, int virtualNodes) {
        Member known = view.members().get(nodeId);
        if (known != null && known.status() != Status.REMOVED) {
            throw new IllegalStateException(nodeId + " is already a member");
        }
        requireNoChange();
        // A higher incarnation tells everyone that this is a new life of a node that was removed.
        long incarnation = known == null ? 1 : known.incarnation() + 1;
        Member joining = new Member(nodeId, address, virtualNodes, Status.JOINING, incarnation, 1);
        put(joining);
        return joining;
    }

    /** Starts a removal. A dead node cannot hand over its data, so it is removed at once. */
    public synchronized Member remove(String nodeId, boolean isDead) {
        Member known = view.members().get(nodeId);
        if (known == null || known.status() == Status.REMOVED) throw new IllegalArgumentException(nodeId + " is not a member");
        boolean finishingThisChange = known.status() != Status.ACTIVE;
        if (!finishingThisChange) {
            requireNoChange();
            if (view.activeCount() - 1 < config.n()) {
                throw new IllegalStateException("Removing " + nodeId + " would leave fewer than N=" + config.n() + " nodes");
            }
        }
        Member updated = known.withStatus(isDead || known.status() == Status.JOINING ? Status.REMOVED : Status.LEAVING);
        put(updated);
        return updated;
    }

    private void requireNoChange() {
        if (view.changeInProgress()) throw new IllegalStateException("Another node is still joining or leaving");
    }

    /** Moves this node to its next status once its data has been copied. */
    public synchronized void finish(Status from, Status to) {
        Member me = view.members().get(self);
        if (me != null && me.status() == from) put(me.withStatus(to));
    }

    public synchronized ClusterConfig changeConfig(com.fasterxml.jackson.databind.JsonNode changes, String user) {
        config = config.change(changes, user + "@" + self, view.activeCount());
        update(view.members());
        events.info("Settings changed by " + user + ": N=" + config.n() + " R=" + config.r() + " W=" + config.w());
        return config;
    }

    private void put(Member member) {
        Map<String, Member> members = new TreeMap<>(view.members());
        members.put(member.nodeId(), member);
        update(members);
        events.info(member.nodeId() + " is now " + member.status());
    }

    private void update(Map<String, Member> members) {
        view = viewOf(members);
        if (file == null) return;
        try {
            Path temp = file.resolveSibling("members.tmp");
            Files.write(temp, Json.bytes(new Saved(List.copyOf(members.values()), config)));
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
