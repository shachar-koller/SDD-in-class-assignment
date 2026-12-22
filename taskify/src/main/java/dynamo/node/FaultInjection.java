package dynamo.node;

import java.util.Set;

/** Simulates a network partition by refusing all traffic to and from some peers. Cleared by a restart. */
public final class FaultInjection {
    private volatile Set<String> blockedPeers = Set.of();

    public Set<String> blockedPeers() {
        return blockedPeers;
    }

    public void block(Set<String> peers) {
        blockedPeers = Set.copyOf(peers);
    }

    public boolean isBlocked(String peer) {
        return peer != null && blockedPeers.contains(peer);
    }
}
