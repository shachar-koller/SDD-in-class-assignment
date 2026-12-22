package dynamo.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dynamo.core.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A small JSON-over-HTTP server on top of the JDK's own, used by nodes and the control service. */
public final class JsonServer {
    static {
        // Without this, small replies on reused connections can wait 40 ms for the client.
        System.setProperty("sun.net.httpserver.nodelay", "true");
        System.setProperty("sun.net.httpserver.maxIdleConnections", "1000");
    }

    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;

    /** Who may call a route. */
    public enum Access { OPEN, OPERATOR, CLUSTER }

    public record Credentials(String user, String password, String clusterSecret, Set<String> allowedOrigins) {
        public Credentials {
            if (user.isBlank() || password.isBlank() || clusterSecret.isBlank()) {
                throw new IllegalArgumentException("Set the operator user, password and cluster secret");
            }
        }
    }

    public record Request(HttpExchange exchange, List<String> pathValues, byte[] body, String user) {
        public String header(String name) {
            return exchange.getRequestHeaders().getFirst(name);
        }

        public String path(int index) {
            return pathValues.get(index);
        }

        public <T> T body(Class<T> type) {
            try {
                T parsed = Json.read(body, type);
                if (parsed == null) throw new HttpError(400, "invalid_request", "The request body is empty");
                return parsed;
            } catch (IOException e) {
                throw new HttpError(400, "invalid_request", "The request body is not valid JSON for this operation");
            }
        }
    }

    /** A body of type byte[] is sent as it is; anything else is sent as JSON. */
    public record Response(int status, Object body, String contentType) {
        public Response(int status, Object body) {
            this(status, body, "application/json");
        }
    }

    public interface Handler {
        Response handle(Request request) throws Exception;
    }

    public static final class HttpError extends RuntimeException {
        final int status;
        final String code;

        public HttpError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private record Route(String method, String[] segments, Access access, Handler handler) {}

    private final HttpServer server;
    private final Credentials credentials;
    private final List<Route> routes = new ArrayList<>();
    /**
     * Ordinary threads on purpose. In Java 21 the JDK's server reads requests while holding a lock, and a
     * virtual thread that waits while holding a lock blocks one of the few system threads they all share.
     */
    private final ExecutorService executor = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("http-", 0).factory());

    public JsonServer(int port, Credentials credentials) throws IOException {
        this.credentials = credentials;
        server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    /** Adds a route. A path segment of {@code *} matches any one segment. */
    public void on(String method, String path, Access access, Handler handler) {
        routes.add(new Route(method, path.split("/", -1), access, handler));
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Response response;
            try {
                addBrowserHeaders(exchange);
                response = exchange.getRequestMethod().equals("OPTIONS")
                        ? new Response(204, null) : route(exchange);
            } catch (HttpError e) {
                response = error(e.status, e.code, e.getMessage());
            } catch (IllegalArgumentException e) {
                response = error(400, "invalid_request", String.valueOf(e.getMessage()));
            } catch (Exception e) {
                response = error(500, "internal_error", e.toString());
            }
            byte[] body = response.body() == null ? new byte[0]
                    : response.body() instanceof byte[] raw ? raw : Json.bytes(response.body());
            exchange.getResponseHeaders().set("Content-Type", response.contentType());
            exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
        }
    }

    private Response route(HttpExchange exchange) throws Exception {
        String[] segments = exchange.getRequestURI().getRawPath().split("/", -1);
        boolean pathExists = false;
        for (Route route : routes) {
            List<String> values = match(route.segments(), segments);
            if (values == null) continue;
            pathExists = true;
            if (!route.method().equals(exchange.getRequestMethod())) continue;
            String user = authorize(exchange, route.access());
            return route.handler().handle(new Request(exchange, values, readBody(exchange), user));
        }
        return pathExists ? error(405, "method_not_allowed", "This address does not support that method")
                : error(404, "unknown_path", "There is nothing at this address");
    }

    private static List<String> match(String[] pattern, String[] segments) {
        if (pattern.length != segments.length) return null;
        List<String> values = new ArrayList<>();
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i].equals("*")) {
                values.add(URLDecoder.decode(segments[i].replace("+", "%2B"), StandardCharsets.UTF_8));
            } else if (!pattern[i].equals(segments[i])) {
                return null;
            }
        }
        return values;
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) throw new HttpError(413, "too_large", "The request is too large");
            return body;
        }
    }

    private String authorize(HttpExchange exchange, Access access) {
        if (access == Access.OPERATOR) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            String expected = basicAuth(credentials.user(), credentials.password());
            if (!same(header, expected)) throw new HttpError(401, "login_required", "Wrong or missing username or password");
            return credentials.user();
        }
        if (access == Access.CLUSTER && !same(exchange.getRequestHeaders().getFirst("X-Cluster-Secret"),
                credentials.clusterSecret())) {
            throw new HttpError(401, "nodes_only", "Only cluster nodes may use this address");
        }
        return null;
    }

    public static String basicAuth(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean same(String given, String expected) {
        return given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    /** Lets the configured web pages, and no others, call this server from a browser. */
    private void addBrowserHeaders(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || !credentials.allowedOrigins().contains(origin)) return;
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", origin);
        headers.set("Vary", "Origin");
        headers.set("Access-Control-Allow-Methods", "GET, PUT, POST, DELETE");
        headers.set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Request-Id, X-Attempt");
        headers.set("Access-Control-Allow-Private-Network", "true");
        headers.set("Access-Control-Max-Age", "600");
    }

    public static Response error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        return new Response(status, body);
    }
}
