package dynamo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class MerkleTreeTest {
    @Test
    void insertionOrderDoesNotMatter() {
        MerkleTree forwards = new MerkleTree();
        MerkleTree backwards = new MerkleTree();
        for (int i = 0; i < 100; i++) {
            forwards.add("key" + i, "hash" + i);
            backwards.add("key" + (99 - i), "hash" + (99 - i));
        }
        assertEquals(forwards.hashes(), backwards.hashes());
        assertEquals(List.of(), MerkleTree.differingBuckets(forwards.hashes(), backwards.hashes()));
    }

    @Test
    void aSingleChangeIsFoundInItsBucket() {
        MerkleTree a = new MerkleTree();
        MerkleTree b = new MerkleTree();
        for (int i = 0; i < 100; i++) {
            a.add("key" + i, "hash" + i);
            b.add("key" + i, i == 42 ? "changed" : "hash" + i);
        }
        assertNotEquals(a.root(), b.root());
        List<Integer> differing = MerkleTree.differingBuckets(a.hashes(), b.hashes());
        assertEquals(1, differing.size());
        assertTrue(a.keysIn(differing.get(0)).containsKey("key42"));
    }

    @Test
    void aMissingKeyIsFound() {
        MerkleTree a = new MerkleTree();
        MerkleTree empty = new MerkleTree();
        a.add("only", "hash");
        assertEquals(1, MerkleTree.differingBuckets(a.hashes(), empty.hashes()).size());
    }
}
