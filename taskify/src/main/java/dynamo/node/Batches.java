package dynamo.node;

import dynamo.core.Version;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.ToLongFunction;

/** Splits large transfers so that one message holds at most 200 keys and roughly 2 MB. */
final class Batches {
    private static final int MAX_ITEMS = 200;
    private static final long MAX_BYTES = 2 * 1024 * 1024;

    private Batches() {}

    static <T> List<List<T>> of(Collection<T> items, ToLongFunction<T> sizeOf) {
        List<List<T>> batches = new ArrayList<>();
        List<T> batch = new ArrayList<>();
        long bytes = 0;
        for (T item : items) {
            long size = sizeOf.applyAsLong(item);
            if (!batch.isEmpty() && (batch.size() == MAX_ITEMS || bytes + size > MAX_BYTES)) {
                batches.add(batch);
                batch = new ArrayList<>();
                bytes = 0;
            }
            batch.add(item);
            bytes += size;
        }
        if (!batch.isEmpty()) batches.add(batch);
        return batches;
    }

    static long size(List<Version> versions) {
        return versions.stream().mapToLong(v -> v.value().length).sum();
    }
}
