package dynamo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RingTest {
    private static Ring ringOf(int nodes) {
        Map<String, Integer> all = new HashMap<>();
        for (int i = 1; i <= nodes; i++) all.put("node" + i, 128);
        return new Ring(all);
    }

    @Test
    void everyNodeComputesTheSameRing() {
        for (int i = 0; i < 100; i++) {
            assertEquals(ringOf(5).preferenceList("key" + i, 3), ringOf(5).preferenceList("key" + i, 3));
        }
    }

    @Test
    void preferenceListHasDistinctPhysicalNodes() {
        Ring ring = ringOf(5);
        for (int i = 0; i < 1000; i++) {
            List<String> nodes = ring.preferenceList("key" + i, 3);
            assertEquals(3, new HashSet<>(nodes).size());
            assertEquals(5, new HashSet<>(ring.walk("key" + i)).size());
        }
    }

    @Test
    void preferenceListIsCappedAtTheClusterSize() {
        assertEquals(2, ringOf(2).preferenceList("key", 3).size());
        assertEquals(List.of(), ringOf(0).preferenceList("key", 3));
    }

    @Test
    void replicasAreSpreadWithin30PercentOfAnEvenShare() {
        Ring ring = ringOf(5);
        Map<String, Integer> counts = new HashMap<>();
        int keys = 20_000;
        for (int i = 0; i < keys; i++) ring.preferenceList("key" + i, 3).forEach(n -> counts.merge(n, 1, Integer::sum));
        double fair = keys * 3 / 5.0;
        counts.forEach((node, count) -> assertTrue(Math.abs(count - fair) < 0.3 * fair, node + " holds " + count));
    }

    @Test
    void addingANodeMovesOnlyItsShareOfKeys() {
        Ring before = ringOf(5);
        Ring after = ringOf(6);
        int moved = 0;
        for (int i = 0; i < 10_000; i++) {
            String oldOwner = before.walk("key" + i).get(0);
            String newOwner = after.walk("key" + i).get(0);
            if (oldOwner.equals(newOwner)) continue;
            assertEquals("node6", newOwner, "Keys may only move to the new node");
            moved++;
        }
        assertTrue(moved > 1000 && moved < 2500, moved + " of 10000 keys moved; about 1667 expected");
    }
}
