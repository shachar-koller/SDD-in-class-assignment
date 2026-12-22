package dynamo.node;

import dynamo.http.JsonServer.Credentials;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Starts a node with settings from environment variables. */
public final class NodeMain {
    private NodeMain() {}

    public static void main(String[] args) throws IOException {
        int virtualNodes = Integer.parseInt(env("VIRTUAL_NODES", "128"));
        List<Member> seeds = new ArrayList<>();
        for (String seed : env("SEEDS", null).split(",")) {
            String[] parts = seed.trim().split("=", 2);
            if (parts.length != 2) throw new IllegalArgumentException("SEEDS looks like node1=host:port,node2=host:port");
            seeds.add(new Member(parts[0], parts[1], virtualNodes, Member.Status.ACTIVE, 1, 1));
        }
        Node node = new Node(new Node.Settings(env("NODE_ID", null), Integer.parseInt(env("PORT", "8080")),
                Path.of(env("DATA_DIR", "/data")), virtualNodes, seeds, credentials(), ClusterConfig.DEFAULT,
                System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT"), true));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                node.stop();
            } catch (IOException e) {
                System.err.println("Problem while stopping: " + e);
            }
        }));
        node.start();
    }

    public static Credentials credentials() {
        return new Credentials(env("DYNAMO_USER", null), env("DYNAMO_PASSWORD", null), env("DYNAMO_CLUSTER_SECRET", null),
                Set.of(env("DYNAMO_ALLOWED_ORIGINS", "http://localhost:8090,http://127.0.0.1:8090").split("\\s*,\\s*")));
    }

    public static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value != null && !value.isBlank()) return value;
        if (fallback == null) throw new IllegalArgumentException("Set the environment variable " + name);
        return fallback;
    }
}
