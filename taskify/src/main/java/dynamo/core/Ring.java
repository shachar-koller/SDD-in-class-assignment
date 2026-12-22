package dynamo.core;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * The consistent-hashing ring (Dynamo paper, sections 4.2 and 4.3).
 *
 * <p>Each node owns many positions ("virtual nodes"). A key belongs to the first position at or
 * after its hash. That position also names the key range, which anti-entropy compares as a unit.
 */
public final class Ring {
    private final TreeMap<BigInteger, String> positions = new TreeMap<>();
    /** For each position, every node in the order found by walking clockwise from it. */
    private final Map<BigInteger, List<String>> walks = new HashMap<>();

    /** @param virtualNodes number of positions for each node ID */
    public Ring(Map<String, Integer> virtualNodes) {
        virtualNodes.forEach((node, count) -> {
            for (int i = 0; i < count; i++) positions.put(hash(node + "#" + i), node);
        });
        for (BigInteger start : positions.keySet()) walks.put(start, walkFrom(start, virtualNodes.size()));
    }

    /** MD5 gives a 128-bit position, as in the paper. */
    public static BigInteger hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
            return new BigInteger(1, digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> walkFrom(BigInteger start, int nodeCount) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (String node : positions.tailMap(start, true).values()) {
            if (found.size() == nodeCount) break;
            found.add(node);
        }
        for (String node : positions.headMap(start, false).values()) {
            if (found.size() == nodeCount) break;
            found.add(node);
        }
        return List.copyOf(found);
    }

    /** The position that owns a key, which identifies the key's range. */
    public BigInteger rangeOf(String key) {
        BigInteger owner = positions.ceilingKey(hash(key));
        return owner != null ? owner : positions.firstKey();
    }

    /** All nodes in the order they should be tried for this key. */
    public List<String> walk(String key) {
        return positions.isEmpty() ? List.of() : walks.get(rangeOf(key));
    }

    /** The first n distinct physical nodes for a key: its preference list. */
    public List<String> preferenceList(String key, int n) {
        return firstN(walk(key), n);
    }

    /** The first n distinct physical nodes for a range returned by {@link #rangeOf}. */
    public List<String> nodesForRange(BigInteger range, int n) {
        return firstN(walks.get(range), n);
    }

    private static List<String> firstN(List<String> nodes, int n) {
        return nodes.subList(0, Math.min(n, nodes.size()));
    }

    public NavigableMap<BigInteger, String> positions() {
        return positions;
    }

    public List<BigInteger> ranges() {
        return new ArrayList<>(positions.keySet());
    }
}
