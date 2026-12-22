package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.client.DynamoClient;
import org.junit.jupiter.api.Test;

class LeaderlessTest {
    @Test
    void everyNodeCanBeLostAndIsNoticedByAllOthers() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            for (String node : cluster.nodes()) {
                cluster.kill(node);
                cluster.awaitHealth(node, "UNREACHABLE");
                for (String other : cluster.nodes()) {
                    DynamoClient client = cluster.client(other);
                    assertTrue(client.put("without-" + node, other.getBytes(), client.get("without-" + node).context()).ok());
                    assertEquals(1, client.get("without-" + node).values().size());
                }
                cluster.start(node);
                cluster.awaitHealth(node, "ALIVE");
            }
        }
    }
}
