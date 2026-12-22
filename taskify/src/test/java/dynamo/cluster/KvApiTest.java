package dynamo.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.cluster.TestCluster.Reply;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class KvApiTest {
    private static TestCluster cluster;

    @BeforeAll
    static void start() throws IOException {
        cluster = new TestCluster();
    }

    @AfterAll
    static void stop() throws IOException {
        cluster.close();
    }

    @Test
    void putThenGetReturnsTheValueAndAContext() throws IOException {
        Reply put = cluster.call("node1", "PUT", "/kv/a%2Fb%20c", Map.of("value", "aGVsbG8="));
        assertEquals(200, put.status());
        assertFalse(put.body().path("context").asText().isEmpty());
        Reply get = cluster.call("node4", "GET", "/kv/a%2Fb%20c", null);
        assertEquals(200, get.status());
        assertEquals("aGVsbG8=", get.body().path("versions").path(0).path("value").asText());
        assertEquals("node4", get.body().path("servedBy").path("receivedBy").asText());
        assertTrue(get.body().path("servedBy").path("replicas").size() >= 2);

        Reply next = cluster.call("node2", "PUT", "/kv/a%2Fb%20c",
                Map.of("value", "Yg==", "context", get.body().path("context").asText()));
        assertEquals(200, next.status());
        assertEquals(1, cluster.call("node3", "GET", "/kv/a%2Fb%20c", null).body().path("versions").size());
    }

    @Test
    void anUnknownKeyIsNotFound() throws IOException {
        Reply reply = cluster.call("node1", "GET", "/kv/never-written", null);
        assertEquals(404, reply.status());
        assertEquals("not_found", reply.body().path("error").asText());
    }

    @Test
    void badRequestsAreRefused() throws IOException {
        assertEquals(400, cluster.call("node1", "PUT", "/kv/x", Map.of()).status());
        assertEquals(400, cluster.call("node1", "PUT", "/kv/x", Map.of("value", "YQ==", "context", "nonsense!")).status());
        assertEquals(400, cluster.call("node1", "PUT", "/kv/" + "k".repeat(257), Map.of("value", "YQ==")).status());
        assertEquals(400, cluster.call("node1", "GET", "/kv/", null).status());
        assertEquals(400, cluster.call("node1", "PUT", "/kv/x", Map.of("value", new byte[1024 * 1024 + 1])).status());
        assertEquals(400, cluster.call("node1", "GET", "/kv/x", null, "X-Request-Id", "not-a-uuid").status());
        assertEquals(404, cluster.call("node1", "GET", "/nothing", null).status());
        assertEquals(405, cluster.call("node1", "DELETE", "/kv/x", null).status());
    }

    @Test
    void operatorAndNodeAddressesAreProtected() throws IOException {
        assertEquals(401, cluster.call("node1", "GET", "/admin/status", null).status());
        assertEquals(401, cluster.call("node1", "GET", "/admin/status", null, "Authorization", "Basic d3Jvbmc6d3Jvbmc=").status());
        assertEquals(401, cluster.call("node1", "POST", "/internal/read", Map.of("key", "x")).status());
        assertEquals(200, cluster.operator("node1", "GET", "/admin/status", null).status());
        assertEquals(200, cluster.call("node1", "GET", "/health", null).status());
    }

    @Test
    void onlyConfiguredPagesMayCallFromABrowser() throws Exception {
        for (String origin : new String[] {"http://allowed.test", "http://evil.test"}) {
            // Java's client treats Origin as a normal header, so this mimics a browser's check.
            HttpResponse<Void> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://" + cluster.address("node1") + "/health"))
                            .header("Origin", origin).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(origin.contains("allowed"),
                    response.headers().firstValue("Access-Control-Allow-Origin").isPresent());
        }
    }
}
