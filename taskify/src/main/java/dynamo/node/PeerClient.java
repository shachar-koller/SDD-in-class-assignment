package dynamo.node;

import dynamo.core.Json;
import dynamo.core.Version;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Calls from this node to other nodes. */
public final class PeerClient {
    public record RawReply(int status, byte[] body) {}

    private final String self;
    private final String clusterSecret;
    private final FaultInjection faults;
    private final Function<String, String> addressOf;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(300))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    public PeerClient(String self, String clusterSecret, FaultInjection faults, Function<String, String> addressOf) {
        this.self = self;
        this.clusterSecret = clusterSecret;
        this.faults = faults;
        this.addressOf = addressOf;
    }

    /** Sends a request and expects success. Any other answer counts as a failure to reach the peer. */
    public <T> T call(String peer, String path, Object body, Class<T> replyType, int timeoutMs) throws IOException {
        RawReply reply = send(peer, path, body, timeoutMs);
        if (reply.status() != 200) throw new IOException(peer + " answered " + reply.status());
        return Json.read(reply.body(), replyType);
    }

    /** Stores versions on a node as its own copy; the node may be this one. */
    public void store(String node, String key, List<Version> versions, Storage own) throws IOException {
        if (node.equals(self)) own.apply(key, versions);
        else call(node, "/internal/write", new Coordinator.WriteRequest(key, versions, null), Map.class, 2000);
    }

    public RawReply send(String peer, String path, Object body, int timeoutMs) throws IOException {
        if (faults.isBlocked(peer)) throw new IOException(peer + " is on the other side of a partition");
        String address = addressOf.apply(peer);
        if (address == null) throw new IOException(peer + " is not a known member");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + address + path))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("X-Node-Id", self)
                .header("X-Cluster-Secret", clusterSecret)
                .POST(HttpRequest.BodyPublishers.ofByteArray(Json.bytes(body)))
                .build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            // 401 and 403 mean the peer refused us as a node, for example because of a partition.
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new IOException(peer + " refused the request");
            }
            return new RawReply(response.statusCode(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    public void close() {
        http.shutdownNow();
    }
}
