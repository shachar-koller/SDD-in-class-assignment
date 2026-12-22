package dynamo.node;

import dynamo.core.Ring;
import dynamo.core.Version;
import dynamo.http.JsonServer.HttpError;
import dynamo.node.Member.Status;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Moves key ranges when nodes join or leave (Dynamo paper, section 4.9).
 *
 * <p>The old owners keep serving until the copy is complete, and old copies are deleted only after every
 * new owner has confirmed. New writes made meanwhile are sent to both; see {@link Coordinator}.
 */
public final class RangeTransfer {
    private final String self;
    private final Storage storage;
    private final Membership membership;
    private final FailureDetector detector;
    private final PeerClient peers;
    private final EventLog events;
    /** The ring for which this node already took a new clock name, so that retries do not take another. */
    private Ring renamedFor;

    public RangeTransfer(String self, Storage storage, Membership membership, FailureDetector detector, PeerClient peers,
            EventLog events) {
        this.self = self;
        this.storage = storage;
        this.membership = membership;
        this.detector = detector;
        this.peers = peers;
        this.events = events;
    }

    /** Does whatever this node's status requires. Runs about once a second. */
    public void run() {
        Membership.View view = membership.view();
        Status status = view.statusOf(self);
        if (status == Status.JOINING) join(view);
        else if (status == Status.LEAVING) leave(view);
        else if (status != null && !view.changeInProgress()) giveAwayForeignKeys(view);
    }

    /** Joining: fetch every key this node will own from all nodes that have it, then start serving. */
    private void join(Membership.View view) {
        int keys = 0;
        for (Member member : view.members().values()) {
            if (!member.isServing() || !detector.isReachable(member.nodeId())) continue;
            try {
                String after = null;
                do {
                    TransferReply page = peers.call(member.nodeId(), "/internal/transfer",
                            TransferRequest.page(self, after), TransferReply.class, 10_000);
                    storage.applyAll(page.records());
                    keys += page.records().size();
                    after = page.next();
                } while (after != null);
            } catch (IOException e) {
                return; // Not every node knows about the join yet, or one just failed. Try again shortly.
            }
        }
        membership.finish(Status.JOINING, Status.ACTIVE);
        events.info("Joined the ring after receiving " + keys + " copies");
    }

    /** One page of the keys that a joining node will own. */
    public TransferReply pageFor(String joiner, String after) {
        Membership.View view = membership.view();
        // Refusing until this node has heard of the join guarantees that it already copies new writes there.
        if (view.statusOf(joiner) != Status.JOINING) {
            throw new HttpError(409, "not_joining", self + " has not heard that " + joiner + " is joining");
        }
        TreeSet<String> keys = new TreeSet<>(storage.keys());
        Map<String, List<Version>> records = new LinkedHashMap<>();
        long bytes = 0;
        for (String key : after == null ? keys : keys.tailSet(after, false)) {
            if (!view.future().preferenceList(key, membership.config().n()).contains(joiner)) continue;
            List<Version> versions = storage.get(key);
            records.put(key, versions);
            bytes += Batches.size(versions);
            if (records.size() == 200 || bytes > 2 * 1024 * 1024) return new TransferReply(records, key);
        }
        return new TransferReply(records, null);
    }

    /** Leaving: copy everything to the nodes that take over, then stop serving. */
    private void leave(Membership.View view) {
        if (sendToOwners(new ArrayList<>(storage.keys()), view.future(), false)) {
            membership.finish(Status.LEAVING, Status.REMOVED);
            storage.startNewIdentity("this node left the ring");
        }
    }

    /** After a change: hand over any keys this node still has but no longer owns, then delete them here. */
    private void giveAwayForeignKeys(Membership.View view) {
        int n = membership.config().n();
        List<String> foreign = storage.keys().stream().filter(key -> !view.home(key, n).contains(self)).toList();
        if (foreign.isEmpty()) return;
        // Copies of these keys are about to disappear, so later writes must not claim to have seen them.
        if (renamedFor != view.ring()) storage.startNewIdentity("some key ranges moved to other nodes");
        renamedFor = view.ring();
        sendToOwners(foreign, view.ring(), true);
    }

    /** Returns true if every reachable owner confirmed every key. */
    private boolean sendToOwners(List<String> keys, Ring ring, boolean deleteAfterwards) {
        int n = membership.config().n();
        boolean complete = true;
        int moved = 0;
        for (List<String> batch : Batches.of(keys, key -> Batches.size(storage.get(key)))) {
            Map<String, String> hashes = new HashMap<>();
            Map<String, Map<String, List<Version>>> byOwner = new HashMap<>();
            for (String key : batch) {
                hashes.put(key, storage.hashOf(key));
                List<Version> versions = storage.get(key);
                if (versions.isEmpty()) continue;
                for (String owner : ring.preferenceList(key, n)) {
                    if (!owner.equals(self)) byOwner.computeIfAbsent(owner, o -> new HashMap<>()).put(key, versions);
                }
            }
            Set<String> failed = new HashSet<>();
            byOwner.forEach((owner, records) -> {
                try {
                    peers.call(owner, "/internal/transfer", TransferRequest.push(records), TransferReply.class, 10_000);
                } catch (IOException e) {
                    failed.add(owner);
                }
            });
            // A dead owner must not block a removal: anti-entropy will bring it up to date later.
            if (failed.stream().anyMatch(detector::isReachable)) complete = false;
            if (!deleteAfterwards) continue;
            for (String key : batch) {
                boolean confirmed = ring.preferenceList(key, n).stream().noneMatch(failed::contains);
                if (confirmed && storage.drop(key, hashes.get(key))) moved++;
            }
        }
        if (moved > 0) events.info("Handed over " + moved + " keys that now belong to other nodes");
        return complete;
    }
}
