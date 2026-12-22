package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.client.DynamoClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class MembershipChangeTest {
    private static void join(TestCluster cluster, String id) throws Exception {
        assertEquals(202, cluster.operator("node1", "POST", "/admin/members",
                Map.of("nodeId", id, "address", cluster.address(id))).status());
    }

    private static void awaitStatus(TestCluster cluster, String id, String status) throws Exception {
        await(20, id + " is " + status + " everywhere", () -> {
            for (String node : cluster.nodes()) if (!cluster.memberStatus(node, id).equals(status)) return false;
            return true;
        });
    }

    private static void assertNoKeyLost(TestCluster cluster, int keys) {
        DynamoClient client = cluster.client(cluster.nodes().toArray(new String[0]));
        for (int i = 0; i < keys; i++) {
            client.spreadLoad();
            var read = client.get("key" + i);
            assertTrue(read.ok(), "key" + i + ": " + read);
            assertEquals(1, read.values().size(), "key" + i);
        }
    }

    @Test
    void aNodeJoinsAndLeavesDuringWritesWithoutLosingKeys() throws Exception {
        try (TestCluster cluster = new TestCluster(4, 1)) {
            DynamoClient client = cluster.client("node1", "node2", "node3", "node4");
            for (int i = 0; i < 100; i++) assertTrue(client.put("key" + i, "v".getBytes(), null).ok());

            AtomicBoolean running = new AtomicBoolean(true);
            List<String> failures = new ArrayList<>();
            List<Integer> written = new ArrayList<>(List.of(100));
            Thread writer = Thread.ofVirtual().start(() -> {
                while (running.get()) {
                    client.spreadLoad();
                    int i = written.get(0);
                    if (!client.put("key" + i, "v".getBytes(), null).ok()) failures.add("key" + i);
                    written.set(0, i + 1);
                }
            });
            join(cluster, "node5");
            awaitStatus(cluster, "node5", "ACTIVE");
            await(5, "node5 holds keys", () -> cluster.status("node5").path("keys").asInt() > 20);
            assertEquals(202, cluster.operator("node3", "DELETE", "/admin/members/node5", null).status());
            awaitStatus(cluster, "node5", "REMOVED");
            running.set(false);
            writer.join();
            assertEquals(List.of(), failures);
            await(15, "node5 has handed over everything", () -> cluster.status("node5").path("keys").asInt() == 0);
            cluster.kill("node5");
            assertNoKeyLost(cluster, written.get(0));

            cluster.start("node5");
            join(cluster, "node5");
            awaitStatus(cluster, "node5", "ACTIVE");
            assertNoKeyLost(cluster, written.get(0));
        }
    }

    @Test
    void aDeadNodeIsRemovedAndItsCopiesAndHintsMoveToTheNewOwners() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            DynamoClient client = cluster.client("node1", "node2", "node3", "node4");
            for (int i = 0; i < 50; i++) client.put("key" + i, "v".getBytes(), null);
            cluster.kill("node5");
            cluster.awaitHealth("node5", "UNREACHABLE");
            for (int i = 50; i < 100; i++) client.put("key" + i, "v".getBytes(), null);
            await(3, "there are hints for node5", () -> cluster.hintsHeld() > 0);

            assertEquals(202, cluster.operator("node2", "DELETE", "/admin/members/node5", null).status());
            awaitStatus(cluster, "node5", "REMOVED");
            await(15, "hints are re-routed", () -> cluster.hintsHeld() == 0);
            await(20, "every key has three copies again", () -> {
                int copies = 0;
                for (String node : cluster.nodes()) copies += cluster.status(node).path("keys").asInt();
                return copies == 300;
            });
            assertNoKeyLost(cluster, 100);
        }
    }

    @Test
    void unsafeChangesAreRefused() throws Exception {
        try (TestCluster cluster = new TestCluster(3, 1)) {
            assertEquals(409, cluster.operator("node1", "DELETE", "/admin/members/node2", null).status());
            assertEquals(400, cluster.operator("node1", "DELETE", "/admin/members/node9", null).status());
            assertEquals(409, cluster.operator("node1", "POST", "/admin/members",
                    Map.of("nodeId", "node2", "address", cluster.address("node2"))).status());
            assertEquals(400, cluster.operator("node1", "POST", "/admin/members",
                    Map.of("nodeId", "bad name", "address", "x:1")).status());
            // node8 does not exist, so it stays JOINING and blocks other changes until it is cancelled.
            assertEquals(202, cluster.operator("node1", "POST", "/admin/members",
                    Map.of("nodeId", "node8", "address", "localhost:1")).status());
            assertEquals(409, cluster.operator("node1", "POST", "/admin/members",
                    Map.of("nodeId", "node4", "address", cluster.address("node4"))).status());
            assertEquals(202, cluster.operator("node1", "DELETE", "/admin/members/node8", null).status());
            join(cluster, "node4");
        }
    }
}
