package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cart.CartService;
import dynamo.cart.CartService.CartResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class PartitionTest {
    @Test
    void bothSidesAcceptWritesAndTheCartsAreMergedAfterwards() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            String key = "cart:bob";
            List<String> left = List.of("node1", "node2");
            List<String> right = List.of("node3", "node4", "node5");
            cluster.partition(left, right);

            new CartService(cluster.client("node1")).add("bob", TestCluster.BOOK, 1);
            new CartService(cluster.client("node4")).add("bob", TestCluster.LAMP, 1);

            cluster.heal();
            await(15, "both versions reach every home node", () -> {
                for (String home : cluster.home(key)) if (cluster.storedOn(home, key).size() != 2) return false;
                return true;
            });
            assertEquals(2, cluster.client().get(key).values().size());

            CartResult merged = new CartService(cluster.client("node2")).show("bob");
            assertTrue(merged.merged());
            assertEquals(List.of(TestCluster.BOOK, TestCluster.LAMP), merged.cart().items());
            await(5, "one version is left everywhere", () -> {
                for (String home : cluster.home(key)) if (cluster.storedOn(home, key).size() != 1) return false;
                return cluster.hintsHeld() == 0;
            });
            CartResult after = new CartService(cluster.client("node5")).show("bob");
            assertTrue(!after.merged());
            assertEquals(2, after.cart().items().size());
        }
    }

    @Test
    void aWriteThatSawTheOldVersionReplacesItOnBothSides() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            var old = cluster.client().put("doc", "old".getBytes(), null);
            for (String home : cluster.home("doc")) await(2, "stored on " + home, () -> cluster.storedOn(home, "doc").equals(List.of("old")));
            cluster.partition(List.of("node1", "node2"), List.of("node3", "node4", "node5"));
            assertTrue(cluster.client("node3").put("doc", "new".getBytes(), old.context()).ok());
            cluster.heal();
            await(15, "only the new version is left", () -> {
                for (String home : cluster.home("doc")) if (!cluster.storedOn(home, "doc").equals(List.of("new"))) return false;
                return true;
            });
        }
    }
}
