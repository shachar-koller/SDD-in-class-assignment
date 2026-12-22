package dynamo.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A hash tree over the keys of one key range (Dynamo paper, section 4.7).
 *
 * <p>Keys are spread over 16 leaf buckets. Each parent is the hash of its children, so two nodes can
 * compare roots first and only look further down where the hashes differ.
 */
public final class MerkleTree {
    public static final int BUCKETS = 16;

    private final List<TreeMap<String, String>> buckets = new ArrayList<>();

    public MerkleTree() {
        for (int i = 0; i < BUCKETS; i++) buckets.add(new TreeMap<>());
    }

    /** @param versionsHash hash of the key's current versions */
    public void add(String key, String versionsHash) {
        buckets.get(Ring.hash(key).intValue() & (BUCKETS - 1)).put(key, versionsHash);
    }

    public Map<String, String> keysIn(int bucket) {
        return buckets.get(bucket);
    }

    /** All hashes: the root at index 0, and the children of i at 2i+1 and 2i+2. */
    public List<String> hashes() {
        String[] nodes = new String[2 * BUCKETS - 1];
        for (int i = 0; i < BUCKETS; i++) nodes[BUCKETS - 1 + i] = Ring.hash(buckets.get(i).toString()).toString(16);
        for (int i = BUCKETS - 2; i >= 0; i--) nodes[i] = Ring.hash(nodes[2 * i + 1] + nodes[2 * i + 2]).toString(16);
        return Arrays.asList(nodes);
    }

    public String root() {
        return hashes().get(0);
    }

    /** Walks down from the root, skipping every branch whose hashes match. */
    public static List<Integer> differingBuckets(List<String> a, List<String> b) {
        List<Integer> found = new ArrayList<>();
        compare(a, b, 0, found);
        return found;
    }

    private static void compare(List<String> a, List<String> b, int node, List<Integer> found) {
        if (a.get(node).equals(b.get(node))) return;
        if (node >= BUCKETS - 1) {
            found.add(node - (BUCKETS - 1));
            return;
        }
        compare(a, b, 2 * node + 1, found);
        compare(a, b, 2 * node + 2, found);
    }
}
