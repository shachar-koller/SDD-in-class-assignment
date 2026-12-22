package dynamo.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cart.CartService;
import dynamo.client.DynamoClient.Result;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class QuorumTest {
    @Test
    void anyNodeAcceptsRequestsAndDataReachesTheHomeNodes() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            for (String node : cluster.nodes()) {
                String key = "from-" + node;
                assertTrue(cluster.client(node).put(key, "x".getBytes(), null).ok());
                for (String home : cluster.home(key)) {
                    TestCluster.await(2, key + " is on " + home, () -> cluster.storedOn(home, key).equals(List.of("x")));
                }
                for (String reader : cluster.nodes()) assertEquals(1, cluster.client(reader).get(key).values().size());
            }
            for (String other : cluster.walk("from-node1").subList(3, 5)) {
                assertEquals(List.of(), cluster.storedOn(other, "from-node1"));
            }
        }
    }

    @Test
    void itemsAddedThroughDifferentNodesAreAllInTheCart() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            new CartService(cluster.client("node1")).add("alice", TestCluster.BOOK, 1);
            new CartService(cluster.client("node2")).add("alice", TestCluster.LAMP, 2);
            new CartService(cluster.client("node3")).add("alice", TestCluster.BOOK, 1);
            var cart = new CartService(cluster.client("node5")).show("alice").cart();
            assertEquals(List.of(TestCluster.BOOK.withQuantity(2), TestCluster.LAMP.withQuantity(2)), cart.items());
        }
    }

    @Test
    void aRetriedRequestIsAppliedOnce() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            String request = UUID.randomUUID().toString();
            // The same write sent through every node, as if each earlier answer had been lost.
            for (String node : cluster.nodes()) {
                assertEquals(200, cluster.call(node, "PUT", "/kv/once", Map.of("value", "YQ=="), "X-Request-Id", request).status());
            }
            Result read = cluster.client().get("once");
            assertEquals(1, read.values().size());
            assertTrue(cluster.client().put("once", "b".getBytes(), read.context()).ok());
            // A late retry must not bring the old value back.
            assertEquals(200, cluster.call("node2", "PUT", "/kv/once", Map.of("value", "YQ=="), "X-Request-Id", request).status());
            Result last = cluster.client().get("once");
            assertEquals(1, last.values().size());
            assertEquals("b", new String(last.values().get(0)));
        }
    }
}
