package dynamo.node;

import dynamo.core.Version;
import dynamo.node.Member.Status;
import dynamo.node.Storage.Hint;
import java.io.IOException;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Delivers writes that were stored here for an unreachable node (Dynamo paper, section 4.6).
 *
 * <p>Failed deliveries are retried after 1, 2, 4, 8 and then every 10 seconds, and at once when the
 * target recovers. A hint is deleted only after the target has confirmed that the data is on disk.
 */
public final class HintedHandoff {
    private static final long MAX_DELAY_MS = 10_000;

    private final Storage storage;
    private final Membership membership;
    private final PeerClient peers;
    private final EventLog events;
    private final Map<String, Boolean> recovered = new ConcurrentHashMap<>();

    public HintedHandoff(Storage storage, Membership membership, PeerClient peers, EventLog events) {
        this.storage = storage;
        this.membership = membership;
        this.peers = peers;
        this.events = events;
    }

    public void targetRecovered(String target) {
        recovered.put(target, true);
    }

    static long delayAfter(int failedAttempts) {
        return Math.min(MAX_DELAY_MS, 1000L << Math.min(failedAttempts, 10));
    }

    /** Tries every hint that is due. Runs a few times per second. */
    public void deliverDueHints() {
        for (String target : storage.hintTargets()) {
            boolean dueNow = recovered.remove(target) != null;
            long now = System.currentTimeMillis();
            List<Hint> due = storage.hintsFor(target).stream().filter(h -> dueNow || h.nextAttemptAt() <= now).toList();
            if (due.isEmpty()) continue;
            Status status = membership.view().statusOf(target);
            if (status == null || status == Status.REMOVED) reroute(due);
            else deliver(target, due);
        }
    }

    private void deliver(String target, List<Hint> hints) {
        int delivered = 0;
        for (List<Hint> batch : Batches.of(hints, h -> Batches.size(h.versions()))) {
            Map<String, List<Version>> records = new LinkedHashMap<>();
            for (Hint h : batch) records.put(h.key(), h.versions());
            try {
                peers.call(target, "/internal/transfer", TransferRequest.push(records), TransferReply.class, 5000);
            } catch (IOException e) {
                long now = System.currentTimeMillis();
                hints.forEach(h -> storage.delayHint(h, now + delayAfter(h.attempts())));
                break;
            }
            batch.forEach(storage::removeHint);
            delivered += batch.size();
        }
        if (delivered > 0) events.info("Delivered " + delivered + " hinted writes to " + target);
    }

    /** The target has left the cluster, so the data goes to the key's current owners instead. */
    private void reroute(List<Hint> hints) {
        for (Hint hint : hints) {
            boolean allStored = true;
            for (String owner : membership.view().home(hint.key(), membership.config().n())) {
                try {
                    peers.store(owner, hint.key(), hint.versions(), storage);
                } catch (IOException e) {
                    allStored = false;
                }
            }
            if (allStored) storage.removeHint(hint);
            else storage.delayHint(hint, System.currentTimeMillis() + delayAfter(hint.attempts()));
        }
        events.info("Re-routed hints for a removed node to the current owners");
    }
}
