package dynamo.core;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;

/**
 * A vector clock (Dynamo paper, section 4.4): for each writer, the highest event that has been seen.
 *
 * <p>Each entry also keeps the time it was last updated. That time is used only to choose which
 * entry to drop when the clock grows too long, as in the paper.
 */
public final class VectorClock {
    public record Entry(long counter, long lastUpdated) {}

    /** The single event that created a version. */
    public record Dot(String actor, long counter) {}

    public static final VectorClock EMPTY = new VectorClock(Map.of());

    private final TreeMap<String, Entry> entries;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public VectorClock(Map<String, Entry> entries) {
        this.entries = new TreeMap<>(entries);
    }

    @JsonValue
    public Map<String, Entry> entries() {
        return entries;
    }

    /** True if this clock has already seen the event. */
    public boolean covers(Dot dot) {
        Entry seen = entries.get(dot.actor());
        return seen != null && seen.counter() >= dot.counter();
    }

    /** True if this clock has seen everything the other one has. */
    public boolean coversAll(VectorClock other) {
        return other.entries.entrySet().stream().allMatch(e -> covers(new Dot(e.getKey(), e.getValue().counter())));
    }

    public VectorClock with(Dot dot, long time) {
        return merge(new VectorClock(Map.of(dot.actor(), new Entry(dot.counter(), time))));
    }

    public VectorClock merge(VectorClock other) {
        TreeMap<String, Entry> merged = new TreeMap<>(entries);
        other.entries.forEach((actor, entry) -> merged.merge(actor, entry, (a, b) -> {
            if (a.counter() != b.counter()) return a.counter() > b.counter() ? a : b;
            return a.lastUpdated() >= b.lastUpdated() ? a : b;
        }));
        return new VectorClock(merged);
    }

    /** Drops the oldest entries until at most {@code limit} remain. */
    public VectorClock truncate(int limit) {
        if (entries.size() <= limit) return this;
        TreeMap<String, Entry> kept = new TreeMap<>(entries);
        while (kept.size() > limit) {
            String oldest = kept.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().lastUpdated())).orElseThrow().getKey();
            kept.remove(oldest);
        }
        return new VectorClock(kept);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VectorClock clock && entries.equals(clock.entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }

    @Override
    public String toString() {
        return entries.toString();
    }
}
