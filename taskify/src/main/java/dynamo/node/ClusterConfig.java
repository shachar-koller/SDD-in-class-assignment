package dynamo.node;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dynamo.core.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Settings shared by the whole cluster. They spread by gossip, and the highest version wins. */
public record ClusterConfig(
        int n, int r, int w,
        int gossipIntervalMs, int heartbeatIntervalMs, int suspectAfterMisses, int unreachableAfterMs,
        int slowReplyMs, int recoverAfterReplies, int replicaTimeoutMs, int requestTimeoutMs,
        int antiEntropyIntervalMs, int clockLimit, long version, String updatedBy) {

    public static final ClusterConfig DEFAULT = new ClusterConfig(
            3, 2, 2, 1000, 1000, 3, 5000, 500, 3, 300, 1000, 5000, 10, 0, "default");

    private static final Set<String> NOT_EDITABLE = Set.of("version", "updatedBy");

    /** Applies the given settings and returns the next version. Throws if a setting is not allowed. */
    public ClusterConfig change(JsonNode changes, String user, int activeNodes) {
        ObjectNode merged = Json.MAPPER.valueToTree(this);
        if (changes == null || !changes.isObject()) throw new IllegalArgumentException("Send settings as a JSON object");
        changes.fields().forEachRemaining(change -> {
            String name = change.getKey();
            if (!merged.has(name) || NOT_EDITABLE.contains(name)) {
                throw new IllegalArgumentException("Unknown setting: " + name);
            }
            if (!change.getValue().isInt()) throw new IllegalArgumentException(name + " must be a whole number");
            merged.set(name, change.getValue());
        });
        merged.put("version", version + 1).put("updatedBy", user);
        ClusterConfig updated = Json.MAPPER.convertValue(merged, ClusterConfig.class);
        updated.validate(activeNodes);
        return updated;
    }

    public void validate(int activeNodes) {
        check(n <= activeNodes, "N is " + n + " but the cluster has only " + activeNodes + " active nodes");
        check(r >= 1 && r <= n, "R must be between 1 and N");
        check(w >= 1 && w <= n, "W must be between 1 and N");
        check(gossipIntervalMs >= 100, "gossipIntervalMs must be at least 100");
        check(heartbeatIntervalMs >= 100, "heartbeatIntervalMs must be at least 100");
        check(suspectAfterMisses >= 1, "suspectAfterMisses must be at least 1");
        check(unreachableAfterMs > heartbeatIntervalMs, "unreachableAfterMs must be longer than heartbeatIntervalMs");
        check(slowReplyMs >= 1, "slowReplyMs must be at least 1");
        check(recoverAfterReplies >= 1, "recoverAfterReplies must be at least 1");
        check(requestTimeoutMs >= 1, "requestTimeoutMs must be at least 1");
        check(replicaTimeoutMs >= 1 && replicaTimeoutMs < requestTimeoutMs,
                "replicaTimeoutMs must be at least 1 and less than requestTimeoutMs");
        check(antiEntropyIntervalMs >= 1000, "antiEntropyIntervalMs must be at least 1000");
        check(clockLimit >= 2, "clockLimit must be at least 2");
    }

    private static void check(boolean ok, String problem) {
        if (!ok) throw new IllegalArgumentException(problem);
    }

    @JsonIgnore
    public List<String> warnings() {
        List<String> warnings = new ArrayList<>();
        if (r + w <= n) {
            warnings.add("Weak consistency: R + W is not greater than N, so a read can miss the latest write");
        }
        return warnings;
    }

    /** True if this version should replace the other one. Ties are broken the same way on every node. */
    public boolean isNewerThan(ClusterConfig other) {
        if (version != other.version) return version > other.version;
        return updatedBy.compareTo(other.updatedBy) > 0;
    }
}
