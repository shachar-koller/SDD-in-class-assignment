package dynamo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.core.VectorClock.Dot;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class VersionTest {
    private static int requests;

    private static Version write(String value, VectorClock context, String actor, long counter) {
        return write(value, context, actor, counter, "request-" + requests++);
    }

    private static Version write(String value, VectorClock context, String actor, long counter, String request) {
        return Version.create(value.getBytes(), context, new Dot(actor, counter), request, 1000 + counter);
    }

    private static Set<String> values(List<Version> versions) {
        return versions.stream().map(v -> new String(v.value())).collect(Collectors.toSet());
    }

    @Test
    void aDescendantReplacesItsAncestorInAnyOrder() {
        Version a = write("a", VectorClock.EMPTY, "A", 1);
        Version b = write("b", a.clock(), "B", 1);
        assertEquals(Set.of("b"), values(Version.reconcile(List.of(a, b))));
        assertEquals(Set.of("b"), values(Version.reconcile(List.of(b, a))));
        assertTrue(b.clock().coversAll(a.clock()));
        assertFalse(a.clock().coversAll(b.clock()));
    }

    @Test
    void concurrentVersionsAreKeptAndAMergeReplacesBoth() {
        Version base = write("base", VectorClock.EMPTY, "A", 1);
        Version left = write("left", base.clock(), "A", 2);
        Version right = write("right", base.clock(), "B", 1);
        List<Version> siblings = Version.reconcile(List.of(base, left, right));
        assertEquals(Set.of("left", "right"), values(siblings));

        Version merged = write("merged", Version.combinedContext(siblings), "C", 1);
        assertEquals(Set.of("merged"), values(Version.reconcile(List.of(left, merged, right))));
    }

    @Test
    void twoWritesFromTheSameContextThroughOneNodeAreBothKept() {
        Version base = write("base", VectorClock.EMPTY, "A", 1);
        Version first = write("first", base.clock(), "A", 2);
        Version second = write("second", base.clock(), "A", 3);
        assertEquals(Set.of("first", "second"), values(Version.reconcile(List.of(base, first, second))));
    }

    @Test
    void oneRequestHandledByTwoCoordinatorsIsOneVersion() {
        Version viaA = write("x", VectorClock.EMPTY, "A", 1, "same");
        Version viaB = write("x", VectorClock.EMPTY, "B", 1, "same");
        List<Version> once = Version.reconcile(List.of(viaB, viaA));
        assertEquals(once.get(0).dot(), Version.reconcile(List.of(viaA, viaB)).get(0).dot());
        assertEquals(1, once.size());
        // A write that saw the single copy replaces both originals.
        Version next = write("y", Version.combinedContext(once), "C", 1);
        assertEquals(Set.of("y"), values(Version.reconcile(List.of(viaA, viaB, next))));
    }

    @Test
    void truncationDropsTheOldestEntryAndCanOnlyAddSiblings() {
        Version oldest = write("oldest", VectorClock.EMPTY, "A", 1);
        VectorClock clock = oldest.clock();
        for (int i = 0; i < 10; i++) clock = clock.with(new Dot("N" + i, 1), 5000 + i);
        VectorClock shorter = clock.truncate(10);
        assertEquals(10, shorter.entries().size());
        assertFalse(shorter.entries().containsKey("A"));
        Version newest = write("newest", shorter, "B", 1);
        assertEquals(Set.of("oldest", "newest"), values(Version.reconcile(List.of(oldest, newest))));
    }

    @Test
    void survivesJsonAndDetectsDamage() throws IOException {
        Version original = write("value", write("a", VectorClock.EMPTY, "A", 7).clock(), "B", 2);
        Version copy = Json.read(Json.bytes(original), Version.class);
        assertEquals(original.dot(), copy.dot());
        assertEquals(original.context(), copy.context());
        assertTrue(copy.isIntact());
        copy.value()[0] ^= 1;
        assertFalse(copy.isIntact());
    }
}
