package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.client.DynamoClient;
import java.util.List;
import org.junit.jupiter.api.Test;

class HintedHandoffTest {
    @Test
    void aMissedWriteIsKeptAsAHintAndDeliveredLater() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            String key = "cart";
            List<String> walk = cluster.walk(key);
            String down = walk.get(1);
            cluster.kill(down);
            cluster.awaitHealth(down, "UNREACHABLE");

            DynamoClient.Result put = cluster.client(walk.get(0)).put(key, "x".getBytes(), null);
            assertTrue(put.ok());
            assertEquals(down, put.body().path("hintedFor").path(0).path("target").asText());
            assertEquals(walk.get(3), put.body().path("hintedFor").path(0).path("heldBy").asText());
            await(2, "one hint is held", () -> cluster.hintsHeldBy(walk.get(3), down) == 1);

            // The hint must also survive a restart of the node that holds it.
            cluster.kill(walk.get(3));
            cluster.start(walk.get(3));
            assertEquals(1, cluster.hintsHeldBy(walk.get(3), down));

            cluster.start(down);
            await(12, "the hint is delivered and deleted", () -> cluster.hintsHeld() == 0);
            assertEquals(List.of("x"), cluster.storedOn(down, key));
            assertEquals(List.of(), cluster.storedOn(walk.get(3), key));
        }
    }

    @Test
    void aHomeNodeKeepsTheHintItselfWhenNobodyElseIsLeft() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            String key = "cart";
            List<String> walk = cluster.walk(key);
            // One home node and one stand-in stay up, so the two missing copies need two hint holders.
            for (String down : List.of(walk.get(1), walk.get(2), walk.get(4))) {
                cluster.kill(down);
                cluster.awaitHealth(down, "UNREACHABLE");
            }
            assertTrue(cluster.client(walk.get(0)).put(key, "x".getBytes(), null).ok());
            for (String down : List.of(walk.get(1), walk.get(2))) {
                await(3, "a hint for " + down, () ->
                        cluster.hintsHeldBy(walk.get(0), down) + cluster.hintsHeldBy(walk.get(3), down) == 1);
            }
            for (String down : List.of(walk.get(1), walk.get(2))) {
                cluster.start(down);
                await(15, "the hint for " + down + " is delivered", () -> cluster.storedOn(down, key).equals(List.of("x")));
            }
        }
    }
}
