package dynamo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.core.Json;
import dynamo.node.Member.Status;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MembershipTest {
    private static final List<Member> SEEDS = IntStream.rangeClosed(1, 4)
            .mapToObj(i -> new Member("node" + i, "host" + i + ":8080", 16, Status.ACTIVE, 1, 1)).toList();

    private static Membership membership(String self, Path file) throws IOException {
        return new Membership(self, file, SEEDS, ClusterConfig.DEFAULT, new EventLog(self, false));
    }

    @Test
    void theNewerEntryWinsAndAStaleOneIsIgnored() throws IOException {
        Membership a = membership("node1", null);
        Membership b = membership("node2", null);
        Membership.Gossip stale = b.message();
        a.add("node5", "host5:8080", 16);
        b.merge(a.message());
        assertEquals(Status.JOINING, b.view().statusOf("node5"));
        a.merge(stale);
        assertEquals(Status.JOINING, a.view().statusOf("node5"));
    }

    @Test
    void aJoiningNodeServesOnlyAfterItHasFinished() throws IOException {
        Membership joiner = membership("node5", null);
        joiner.add("node5", "host5:8080", 16);
        assertTrue(joiner.view().ring().positions().values().stream().noneMatch("node5"::equals));
        assertTrue(joiner.view().future().positions().containsValue("node5"));
        joiner.finish(Status.JOINING, Status.ACTIVE);
        assertTrue(joiner.view().ring().positions().containsValue("node5"));
    }

    @Test
    void onlyOneChangeAtATimeAndNeverBelowN() throws IOException {
        Membership m = membership("node1", null);
        m.remove("node4", false);
        assertEquals(Status.LEAVING, m.view().statusOf("node4"));
        assertThrows(IllegalStateException.class, () -> m.add("node5", "host5:8080", 16));
        assertThrows(IllegalStateException.class, () -> m.remove("node3", false));
        m.remove("node4", true);
        assertEquals(Status.REMOVED, m.view().statusOf("node4"));
        assertThrows(IllegalStateException.class, () -> m.remove("node3", false), "N=3 needs three nodes");
    }

    @Test
    void aRemovedNodeReturnsOnlyWithAHigherIncarnation() throws IOException {
        Membership m = membership("node1", null);
        Membership.Gossip before = m.message();
        m.remove("node4", true);
        m.merge(before);
        assertEquals(Status.REMOVED, m.view().statusOf("node4"));
        assertEquals(2, m.add("node4", "host4:8080", 16).incarnation());
        assertEquals(Status.JOINING, m.view().statusOf("node4"));
    }

    @Test
    void settingsSpreadAndSurviveARestart(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("members.json");
        Membership a = membership("node1", null);
        Membership b = membership("node2", file);
        a.changeConfig(Json.MAPPER.readTree("{\"w\":1}"), "operator");
        b.merge(a.message());
        assertEquals(1, b.config().w());
        assertEquals(1, membership("node2", file).config().w());
    }

    @Test
    void badSettingsAreRefused() throws IOException {
        Membership m = membership("node1", null);
        for (String bad : List.of("{\"n\":5}", "{\"r\":0}", "{\"w\":4}", "{\"clockLimit\":1}", "{\"unknown\":1}",
                "{\"version\":9}", "{\"n\":\"3\"}", "[]", "{\"replicaTimeoutMs\":5000}")) {
            assertThrows(IllegalArgumentException.class, () -> m.changeConfig(Json.MAPPER.readTree(bad), "operator"), bad);
        }
        assertEquals(ClusterConfig.DEFAULT, m.config());
    }

    @Test
    void weakSettingsAreAllowedWithAWarning() throws IOException {
        Membership m = membership("node1", null);
        assertEquals(1, m.changeConfig(Json.MAPPER.readTree("{\"r\":1,\"w\":1}"), "operator").warnings().size());
        assertEquals(0, ClusterConfig.DEFAULT.warnings().size());
    }
}
