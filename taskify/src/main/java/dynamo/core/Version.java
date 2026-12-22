package dynamo.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import dynamo.core.VectorClock.Dot;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * One stored version of a value (Dynamo paper, section 4.4).
 *
 * <p>{@code context} is everything the writer had seen, and {@code dot} is the event that created
 * this version. The paper joins the two into one clock. Keeping them apart means that two writes
 * made from the same context through the same node are correctly recognised as concurrent.
 */
public record Version(byte[] value, VectorClock context, Dot dot, String requestId, long timestamp, long checksum) {
    private static final Comparator<Version> BY_DOT =
            Comparator.comparing((Version v) -> v.dot().actor()).thenComparingLong(v -> v.dot().counter());

    public static Version create(byte[] value, VectorClock context, Dot dot, String requestId, long timestamp) {
        return new Version(value, context, dot, requestId, timestamp, crc(value));
    }

    public static long crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** False if the stored bytes were damaged. */
    @JsonIgnore
    public boolean isIntact() {
        return value != null && crc(value) == checksum;
    }

    /** The full clock of this version: what the writer had seen plus the write itself. */
    public VectorClock clock() {
        return context.with(dot, timestamp);
    }

    /** True if the other version was written by someone who had already seen this one. */
    public boolean isObsoleteBecauseOf(Version other) {
        return !dot.equals(other.dot) && other.context.covers(dot);
    }

    /** Syntactic reconciliation: drops obsolete versions and keeps all concurrent ones. */
    public static List<Version> reconcile(Collection<Version> versions) {
        TreeMap<Dot, Version> byDot = new TreeMap<>(
                Comparator.comparing(Dot::actor).thenComparingLong(Dot::counter));
        for (Version v : versions) byDot.merge(v.dot(), v, (a, b) -> a.withContext(a.context.merge(b.context)));

        // The same request handled by two coordinators is one write, so keep a single copy.
        TreeMap<String, Version> byRequest = new TreeMap<>();
        for (Version v : byDot.values()) {
            byRequest.merge(v.requestId(), v, (kept, duplicate) ->
                    kept.withContext(kept.context.merge(duplicate.clock())));
        }

        List<Version> current = new ArrayList<>();
        for (Version v : byRequest.values()) {
            if (byDot.values().stream().noneMatch(v::isObsoleteBecauseOf)) current.add(v);
        }
        current.sort(BY_DOT);
        return List.copyOf(current);
    }

    /** The context a reader should send back with its next write. */
    public static VectorClock combinedContext(Collection<Version> versions) {
        VectorClock combined = VectorClock.EMPTY;
        for (Version v : versions) combined = combined.merge(v.clock());
        return combined;
    }

    private Version withContext(VectorClock newContext) {
        return new Version(value, newContext, dot, requestId, timestamp, checksum);
    }
}
