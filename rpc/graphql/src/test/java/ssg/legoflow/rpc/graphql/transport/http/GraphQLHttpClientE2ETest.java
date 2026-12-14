package ssg.legoflow.rpc.graphql.transport.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.rpc.graphql.execution.ExecutionResult;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire tests for {@link GraphQLHttpClient}: a self-started loopback HTTP
 * server (JDK HttpServer, the same self-started-server pattern the upnp
 * tests use) answers with canned GraphQL-over-HTTP responses, exercising
 * the client's data / error / invalid-JSON / connection-failure paths and
 * its optional operationName, variables, and custom-header branches.
 */
@Timeout(120)
class GraphQLHttpClientE2ETest {

    private static HttpServer server;
    private static String base;
    private static final Object[] seenBodies = new Object[1];
    private static final Object[] seenHeaders = new Object[1];

    @BeforeAll
    static void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> {
            capture(ex);
            respond(ex, 200, "{\"data\":{\"hello\":\"world\"}}");
        });
        server.createContext("/err", ex -> {
            capture(ex);
            respond(ex, 200, "{\"data\":null,\"errors\":[{\"message\":\"boom\"}]}");
        });
        // Valid JSON that is NOT an object: JsonCodec.decodeObject returns
        // null for non-map JSON, which the client maps to an error. (A body
        // that is not JSON at all makes the codec throw — documented
        // behavior, left as-is per "do not hide issues".)
        server.createContext("/badjson", ex -> {
            capture(ex);
            respond(ex, 200, "[1,2,3]");
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) server.stop(0);
    }

    private static void capture(com.sun.net.httpserver.HttpExchange ex) throws IOException {
        seenBodies[0] = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        var h = ex.getRequestHeaders().getFirst("X-Api-Key");
        seenHeaders[0] = h;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/graphql+json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    void executesQueryAndReturnsData() {
        try (var client = new GraphQLHttpClient(base + "/ok", Map.of("X-Api-Key", "secret-key"))) {
            var result = client.execute("{ hello }", "greet", Map.of("who", "world"));
            assertThat(result.hasErrors()).isFalse();
            @SuppressWarnings("unchecked")
            var data = (Map<String, Object>) result.getData();
            assertThat(data).containsEntry("hello", "world");

            // operationName + variables + custom headers are all sent
            assertThat((String) seenHeaders[0]).isEqualTo("secret-key");
            String body = (String) seenBodies[0];
            assertThat(body).contains("\"query\":\"{ hello }\"");
            assertThat(body).contains("\"operationName\":\"greet\"");
            assertThat(body).contains("\"variables\"");
            assertThat(client.name()).isEqualTo("http");
        }
    }

    @Test
    void returnsServerErrorsAsGraphQLErrors() {
        try (var client = new GraphQLHttpClient(base + "/err")) {
            var result = client.execute("{ boom }", null, null);
            assertThat(result.hasErrors()).isTrue();
            assertThat(result.getErrors()).hasSize(1);
            assertThat(result.getErrors().get(0).message()).isEqualTo("boom");
        }
    }

    @Test
    void nonObjectJsonBodyYieldsError() {
        try (var client = new GraphQLHttpClient(base + "/badjson")) {
            var result = client.execute("{ hello }", null, null);
            assertThat(result.hasErrors()).isTrue();
            assertThat(result.getErrors().get(0).message()).contains("Invalid JSON");
        }
    }

    @Test
    void connectionFailureYieldsError() throws Exception {
        // Port probed-then-closed: nothing listens there, so the JDK client
        // throws IOException and the client maps it to a GraphQL error.
        int closedPort;
        try (var probe = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = probe.getLocalPort();
        }
        try (var client = new GraphQLHttpClient("http://127.0.0.1:" + closedPort + "/ok")) {
            var result = client.execute("{ hello }", null, null);
            assertThat(result.hasErrors()).isTrue();
            assertThat(result.getErrors().get(0).message()).contains("HTTP request failed");
        }
    }

    @Test
    void executeWithoutOptionalPartsSendsMinimalBody() {
        try (var client = new GraphQLHttpClient(base + "/ok")) {
            var result = client.execute("{ hello }", null, null);
            assertThat(result.hasErrors()).isFalse();
            String body = (String) seenBodies[0];
            assertThat(body).doesNotContain("operationName");
            assertThat(body).doesNotContain("variables");
        }
    }
}
