package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cart.CartService;
import dynamo.cart.CartService.CartResult;
import dynamo.client.DynamoClient;
import dynamo.client.DynamoClient.Result;
import dynamo.client.DynamoClient.Status;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class NodeFailureTest {
    @Test
    void readsAndWritesSucceedWhileEachNodeIsKilledInTurn() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            DynamoClient client = cluster.client();
            List<String> failures = new ArrayList<>();
            AtomicBoolean running = new AtomicBoolean(true);
            Thread traffic = Thread.ofVirtual().start(() -> {
                for (int i = 0; running.get(); i++) {
                    client.spreadLoad();
                    String key = "k" + i % 50;
                    Result read = client.get(key);
                    if (!read.ok() && read.status() != Status.NOT_FOUND) failures.add("get " + read);
                    Result write = client.put(key, "v".getBytes(), read.context());
                    if (!write.ok()) failures.add("put " + write);
                }
            });
            for (String node : cluster.nodes()) {
                cluster.kill(node);
                Thread.sleep(1200);
                cluster.start(node);
                cluster.awaitHealth(node, "ALIVE");
            }
            running.set(false);
            traffic.join();
            assertEquals(List.of(), failures);
        }
    }

    @Test
    void addsWorkWithTwoHomeNodesDownAndNothingIsLost() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            String key = "cart:alice";
            List<String> walk = cluster.walk(key);
            CartService carts = new CartService(cluster.client());
            carts.add("alice", TestCluster.BOOK, 1);
            for (String home : cluster.home(key)) await(2, "the cart is on " + home, () -> !cluster.storedOn(home, key).isEmpty());

            cluster.kill(walk.get(0), walk.get(1));
            // One home node is left and the stand-ins have no copy: this must not look like an empty cart.
            Result read = cluster.client(walk.get(3)).get(key);
            assertEquals(Status.INSUFFICIENT_REPLICAS, read.status());
            assertEquals(1, read.body().path("responded").asInt());
            assertEquals(1, read.values().size());

            CartResult added = carts.add("alice", TestCluster.LAMP, 1);
            assertTrue(added.partial());
            assertEquals(2, added.cart().items().size());

            cluster.start(walk.get(0));
            cluster.start(walk.get(1));
            await(15, "the hints are delivered", () -> cluster.hintsHeld() == 0);
            assertEquals(List.of(TestCluster.BOOK, TestCluster.LAMP), carts.show("alice").cart().items());
        }
    }

    @Test
    void anAddWorksWithoutAnyHomeNodeAndIsMergedLater() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            List<String> walk = cluster.walk("cart:bob");
            CartService carts = new CartService(cluster.client());
            carts.add("bob", TestCluster.BOOK, 1);
            for (String home : walk.subList(0, 3)) await(2, "stored on " + home, () -> !cluster.storedOn(home, "cart:bob").isEmpty());
            cluster.kill(walk.get(0), walk.get(1), walk.get(2));
            assertTrue(carts.add("bob", TestCluster.LAMP, 1).partial());
            for (int i = 0; i < 3; i++) cluster.start(walk.get(i));
            await(15, "the hints are delivered", () -> cluster.hintsHeld() == 0);
            assertEquals(List.of(TestCluster.BOOK, TestCluster.LAMP), carts.show("bob").cart().items());
        }
    }

    @Test
    void withFewerThanWNodesAWriteFailsHonestly() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            cluster.kill("node1", "node2", "node3", "node4");
            for (String dead : List.of("node1", "node2", "node3", "node4")) cluster.awaitHealth(dead, "UNREACHABLE");
            Result put = cluster.client("node5").put("key", "x".getBytes(), null);
            assertEquals(Status.INSUFFICIENT_REPLICAS, put.status());
            assertEquals(List.of(), cluster.storedOn("node5", "key"));
            // With W=1 the last node may accept it.
            assertEquals(200, cluster.operator("node5", "PUT", "/admin/config", java.util.Map.of("w", 1)).status());
            assertTrue(cluster.client("node5").put("key", "x".getBytes(), null).ok());
        }
    }
}
