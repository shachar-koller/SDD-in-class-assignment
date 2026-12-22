package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.client.DynamoClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConvergenceTest {
    @Test
    void aNodeCatchesUpWithoutHints() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            cluster.kill("node3");
            cluster.awaitHealth("node3", "UNREACHABLE");
            writeKeys(cluster);
            await(3, "hints exist", () -> cluster.hintsHeld() > 0);
            Thread.sleep(500); // let the last background copies arrive before clearing
            for (String node : cluster.nodes()) cluster.operator(node, "DELETE", "/admin/hints/node3", null);
            assertEquals(0, cluster.hintsHeld());
            cluster.start("node3");
            awaitAllKeysOn(cluster, "node3");
            await(15, "no differing ranges are left", () -> {
                for (String node : cluster.nodes()) if (cluster.status(node).path("differingRanges").asInt() != 0) return false;
                return true;
            });
        }
    }

    @Test
    void aNodeWithAnEmptyDiskIsFilledAgain() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            writeKeys(cluster);
            cluster.kill("node2");
            cluster.eraseDisk("node2");
            cluster.start("node2");
            awaitAllKeysOn(cluster, "node2");
        }
    }

    @Test
    void siblingsAreCopiedAsSiblings() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            List<String> home = cluster.home("s");
            cluster.client(home.get(0)).put("s", "a".getBytes(), null);
            cluster.client(home.get(0)).put("s", "b".getBytes(), null);
            cluster.kill(home.get(2));
            cluster.eraseDisk(home.get(2));
            cluster.start(home.get(2));
            await(15, "both siblings are restored", () -> cluster.storedOn(home.get(2), "s").equals(List.of("a", "b")));
        }
    }

    @Test
    void aReadRepairsAnOldReplica() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            // Anti-entropy is slowed down so that only read repair can explain the result.
            cluster.operator("node1", "PUT", "/admin/config", Map.of("antiEntropyIntervalMs", 600_000));
            for (String node : cluster.nodes()) {
                await(5, "settings reach " + node, () -> cluster.status(node).path("config").path("version").asInt() == 1);
            }
            Thread.sleep(1200); // finish the wait that began with the old interval
            List<String> home = cluster.home("r");
            cluster.kill(home.get(2));
            cluster.awaitHealth(home.get(2), "UNREACHABLE");
            cluster.client(home.get(0)).put("r", "x".getBytes(), null);
            await(3, "the hint is stored", () -> cluster.hintsHeld() == 1);
            for (String node : cluster.nodes()) cluster.operator(node, "DELETE", "/admin/hints/" + home.get(2), null);
            cluster.start(home.get(2));
            cluster.awaitHealth(home.get(2), "ALIVE");
            assertEquals(List.of(), cluster.storedOn(home.get(2), "r"));
            assertTrue(cluster.client(home.get(0)).get("r").ok());
            await(3, "the replica is repaired", () -> cluster.storedOn(home.get(2), "r").equals(List.of("x")));
        }
    }

    @Test
    void aCorruptedCopyIsIgnoredAndRepaired() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            DynamoClient client = cluster.client();
            client.put("c", "good".getBytes(), null);
            List<String> home = cluster.home("c");
            for (String node : home) await(2, "stored on " + node, () -> cluster.storedOn(node, "c").equals(List.of("good")));
            assertEquals(200, cluster.operator(home.get(0), "POST", "/admin/faults/corrupt", Map.of("key", "c")).status());

            assertEquals("good", new String(cluster.client(home.get(0)).get("c").values().get(0)));
            await(3, "the copy is repaired", () -> cluster.storedOn(home.get(0), "c").equals(List.of("good")));
            assertTrue(cluster.operator(home.get(0), "GET", "/admin/logs", null).body().toString().contains("Bad checksum"));
            assertTrue(cluster.operator(home.get(0), "GET", "/admin/audit", null).body().toString().contains("corrupt copy"));
        }
    }

    private static void writeKeys(TestCluster cluster) throws Exception {
        DynamoClient client = cluster.client(cluster.nodes().toArray(new String[0]));
        for (int i = 0; i < 100; i++) assertTrue(client.put("key" + i, ("v" + i).getBytes(), null).ok());
    }

    private static void awaitAllKeysOn(TestCluster cluster, String node) throws Exception {
        for (int i = 0; i < 100; i++) {
            String key = "key" + i;
            String value = "v" + i;
            if (!cluster.home(key).contains(node)) continue;
            await(30, key + " is on " + node, () -> cluster.storedOn(node, key).equals(List.of(value)));
        }
    }
}
