package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cart.CartService;
import dynamo.cart.ItemForSale;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class ConcurrentWriteTest {
    @Test
    void manyClientsAddingToOneCartLoseNoItem() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            List<Future<?>> adds = new ArrayList<>();
            try (ExecutorService shoppers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 40; i++) {
                    ItemForSale item = new ItemForSale("item" + i, "Item " + i, 100, 1);
                    // Half go through one node, so that it coordinates writes made from the same context.
                    CartService carts = new CartService(cluster.client(i % 2 == 0 ? "node1" : "node" + (1 + i % 5)));
                    adds.add(shoppers.submit(() -> carts.add("family", item, 1)));
                }
            }
            for (Future<?> add : adds) add.get();
            CartService carts = new CartService(cluster.client());
            assertEquals(40, carts.show("family").cart().items().size());
            await(5, "the cart settles to one version", () -> !carts.show("family").merged());
            assertEquals(40, carts.show("family").cart().items().size());
            assertTrue(cluster.nodes().size() == 5);
        }
    }
}
