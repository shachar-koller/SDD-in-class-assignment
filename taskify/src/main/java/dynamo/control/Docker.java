package dynamo.control;

import dynamo.core.Json;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** The few container actions the demo needs. */
interface Docker {
    /** State of every node container, such as "running", "exited" or "created", by node ID. */
    Map<String, String> states() throws IOException;

    void kill(String nodeId) throws IOException;

    void start(String nodeId) throws IOException;

    /** Uses the docker command. Containers are named dynamo-node1, dynamo-node2 and so on. */
    final class CommandLine implements Docker {
        private static final String PREFIX = "dynamo-";

        @Override
        public Map<String, String> states() throws IOException {
            Map<String, String> states = new TreeMap<>();
            String output = run("ps", "--all", "--filter", "name=^dynamo-node[0-9]+$", "--format", "json");
            for (String line : output.lines().toList()) {
                var container = Json.MAPPER.readTree(line);
                states.put(container.path("Names").asText().substring(PREFIX.length()), container.path("State").asText());
            }
            return states;
        }

        @Override
        public void kill(String nodeId) throws IOException {
            run("kill", PREFIX + nodeId);
        }

        @Override
        public void start(String nodeId) throws IOException {
            run("start", PREFIX + nodeId);
        }

        private static String run(String... arguments) throws IOException {
            List<String> command = new ArrayList<>(List.of("docker"));
            command.addAll(List.of(arguments));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try {
                String output = new String(process.getInputStream().readAllBytes());
                if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IOException("docker " + arguments[0] + " failed: " + output.strip());
                }
                return output;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }
}
