package dynamo.node;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Decides which peers this node can currently reach (Dynamo paper, section 4.8.3).
 *
 * <p>The result is a local opinion: it changes where requests are sent, but never who is a member or
 * who owns a key.
 */
public final class FailureDetector {
    public enum State { ALIVE, SUSPECT, UNREACHABLE, RECOVERING }

    public record PeerHealth(State state, long lastContact, int missedInARow, long lastLatencyMs, int goodInARow) {}

    private final Map<String, PeerHealth> peers = new ConcurrentHashMap<>();
    private final Supplier<ClusterConfig> config;
    private final LongSupplier clock;
    private final EventLog events;
    private volatile Consumer<String> onRecovery = peer -> {};

    /** @param clock current time in milliseconds */
    public FailureDetector(Supplier<ClusterConfig> config, LongSupplier clock, EventLog events) {
        this.config = config;
        this.clock = clock;
        this.events = events;
    }

    public void onRecovery(Consumer<String> action) {
        onRecovery = action;
    }

    private PeerHealth current(String peer) {
        return peers.computeIfAbsent(peer, p -> new PeerHealth(State.ALIVE, clock.getAsLong(), 0, 0, 0));
    }

    public State stateOf(String peer) {
        return current(peer).state();
    }

    /** False only for peers that have been silent for a while. Suspects are still worth trying. */
    public boolean isReachable(String peer) {
        return stateOf(peer) != State.UNREACHABLE;
    }

    public void heartbeatAnswered(String peer, long latencyMs) {
        update(peer, old -> {
            ClusterConfig c = config.get();
            boolean slow = latencyMs > c.slowReplyMs();
            int missed = slow ? old.missedInARow() + 1 : 0;
            int good = slow ? 0 : old.goodInARow() + 1;
            State next = switch (old.state()) {
                case UNREACHABLE -> State.RECOVERING;
                case RECOVERING -> good >= c.recoverAfterReplies() ? State.ALIVE : State.RECOVERING;
                case ALIVE, SUSPECT -> {
                    if (missed >= c.suspectAfterMisses()) yield State.SUSPECT;
                    yield slow ? old.state() : State.ALIVE;
                }
            };
            return new PeerHealth(next, clock.getAsLong(), missed, latencyMs, good);
        });
    }

    public void heartbeatMissed(String peer) {
        update(peer, old -> {
            ClusterConfig c = config.get();
            int missed = old.missedInARow() + 1;
            boolean silent = clock.getAsLong() - old.lastContact() >= c.unreachableAfterMs();
            State next = silent || old.state() == State.UNREACHABLE ? State.UNREACHABLE
                    : missed >= c.suspectAfterMisses() ? State.SUSPECT : old.state();
            return new PeerHealth(next, old.lastContact(), missed, old.lastLatencyMs(), 0);
        });
    }

    private void update(String peer, java.util.function.UnaryOperator<PeerHealth> change) {
        State before;
        State after;
        synchronized (this) {
            PeerHealth old = current(peer);
            PeerHealth updated = change.apply(old);
            peers.put(peer, updated);
            before = old.state();
            after = updated.state();
        }
        if (before == after) return;
        events.info(peer + " went from " + before + " to " + after);
        if (after == State.RECOVERING) onRecovery.accept(peer);
    }

    public void forget(String peer) {
        peers.remove(peer);
    }

    public Map<String, PeerHealth> all() {
        return new TreeMap<>(peers);
    }
}
