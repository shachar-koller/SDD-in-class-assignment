package dynamo.cluster;

import static dynamo.cluster.TestCluster.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cluster.TestCluster.Reply;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigChangeTest {
    @Test
    void aChangeReachesEveryNodeWithAWarningAndAnAuditEntry() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            Reply reply = cluster.operator("node2", "PUT", "/admin/config", Map.of("r", 1, "w", 1));
            assertEquals(200, reply.status());
            assertEquals(1, reply.body().path("warnings").size());
            for (String node : cluster.nodes()) {
                await(10, "settings reach " + node, () -> cluster.status(node).path("config").path("w").asInt() == 1);
            }
            assertEquals("operator@node2", cluster.status("node5").path("config").path("updatedBy").asText());
            Reply read = cluster.call("node3", "GET", "/kv/unknown", null);
            assertEquals(404, read.status());

            var entry = cluster.operator("node2", "GET", "/admin/audit", null).body().path(0);
            assertEquals("operator", entry.path("user").asText());
            assertEquals("change settings", entry.path("action").asText());
            assertEquals(1, entry.path("parameters").path("w").asInt());
            assertEquals("ok", entry.path("result").asText());
        }
    }

    @Test
    void impossibleSettingsAndWrongLoginsAreRefused() throws Exception {
        try (TestCluster cluster = new TestCluster()) {
            Reply tooMany = cluster.operator("node1", "PUT", "/admin/config", Map.of("n", 6));
            assertEquals(400, tooMany.status());
            assertTrue(tooMany.body().path("message").asText().contains("5 active nodes"));
            assertEquals(401, cluster.call("node1", "PUT", "/admin/config", Map.of("w", 1)).status());
            assertEquals(2, cluster.status("node1").path("config").path("w").asInt());
            assertTrue(cluster.operator("node1", "GET", "/admin/audit", null).body().toString().contains("refused"));
        }
    }
}
