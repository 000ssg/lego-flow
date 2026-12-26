package ssg.legoflow.http.client;

import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.server.HttpServerHost;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

/**
 * Loopback E2E for the real client: lego {@link HttpClient} on the wire
 * against a self-started {@link HttpServerHost} and raw-socket peers.
 * This is the forward path the old stub-based client never exercised.
 */
class HttpClientSocketTest {

    /**
     * The client's read budget for positive-path tests rides the D-38
     * 30 s scale: this suite runs in a CI part worker under the
     * documented 5–15 s dispatch regime, and a budget shorter than the
     * regime fails under load instead of detecting a hang. The
     * timeout-branch pins below keep their fast values.
     */
    private static final Duration READ_BUDGET = Duration.ofSeconds(30);

    private static ClientConfig config(Duration readTimeout) {
        var config = new ClientConfig(StandardProfiles.clientMinimal());
        config.setConnectTimeout(Duration.ofSeconds(5));
        config.setReadTimeout(readTimeout);
        return config;
    }

    @Test
    void testGetReturnsServerBody() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> {
                    var response = HttpResponse.of(HttpStatus.OK, "client-ok");
                    response.getHeaders().set(HttpHeaders.CONTENT_TYPE, "text/plain");
                    return response;
                });
        host.start();
        try {
            var client = new HttpClient(config(READ_BUDGET));
            var response = client.send("127.0.0.1", host.getPort(),
                    HttpRequest.of(HttpMethod.GET, "/x"));
            assertThat(response.getStatus().code()).isEqualTo(200);
            assertThat(response.getBodyAsString()).isEqualTo("client-ok");
            assertThat(response.getHeaders().get(HttpHeaders.CONTENT_TYPE))
                    .isEqualTo("text/plain");
        } finally {
            host.close();
        }
    }

    @Test
    void testPostBodyRoundTrip() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> {
                    var body = request.getBody();
                    var bytes = new byte[body.remaining()];
                    body.duplicate().get(bytes);
                    return HttpResponse.of(HttpStatus.OK,
                            new String(bytes, StandardCharsets.UTF_8));
                });
        host.start();
        try {
            var client = new HttpClient(config(READ_BUDGET));
            var request = HttpRequest.of(HttpMethod.POST, "/echo");
            request.setBody(ByteBuffer.wrap("round-trip".getBytes(StandardCharsets.UTF_8)));
            var response = client.send("127.0.0.1", host.getPort(), request);
            assertThat(response.getBodyAsString()).isEqualTo("round-trip");
        } finally {
            host.close();
        }
    }

    @Test
    void testErrorStatusPassesThrough() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.NOT_FOUND, "no such thing"));
        host.start();
        try {
            var client = new HttpClient(config(READ_BUDGET));
            var response = client.send("127.0.0.1", host.getPort(),
                    HttpRequest.of(HttpMethod.GET, "/missing"));
            assertThat(response.getStatus().code()).isEqualTo(404);
            assertThat(response.getBodyAsString()).isEqualTo("no such thing");
        } finally {
            host.close();
        }
    }

    @Test
    void testRequestCarriesHostAndConnectionHeaders() throws Exception {
        // The peer records the request line and headers it received.
        var recorded = new StringBuilder();
        try (var server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            var thread = Thread.ofVirtual().start(() -> {
                try (var client = server.accept()) {
                    var in = client.getInputStream();
                    var out = client.getOutputStream();
                    var all = new java.io.ByteArrayOutputStream();
                    var chunk = new byte[8192];
                    int n;
                    // Read until the header section is complete
                    while ((n = in.read(chunk)) != -1) {
                        all.write(chunk, 0, n);
                        if (all.toString(StandardCharsets.UTF_8).contains("\r\n\r\n")) {
                            break;
                        }
                    }
                    recorded.append(all.toString(StandardCharsets.UTF_8));
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                            + "Connection: close\r\n\r\nok").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                    // closed
                }
            });
            try {
                var client = new HttpClient(config(READ_BUDGET));
                var response = client.send("127.0.0.1", server.getLocalPort(),
                        HttpRequest.of(HttpMethod.GET, "/probe"));
                assertThat(response.getBodyAsString()).isEqualTo("ok");
            } finally {
                thread.interrupt();
            }
        }
        // Header names are serialized lowercase by the codec (legal per
        // RFC 7230 §3.2 — field names are case-insensitive).
        var lower = recorded.toString().toLowerCase();
        assertThat(recorded.toString()).contains("GET /probe HTTP/1.1");
        assertThat(lower).contains("host: 127.0.0.1:");
        assertThat(lower).contains("connection: close");
    }

    @Test
    void testLengthLessResponseIsReadToEof() throws Exception {
        // A raw peer that answers WITHOUT a Content-Length and then
        // closes — the client must read the body to EOF.
        try (var server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            var thread = Thread.ofVirtual().start(() -> {
                try (var client = server.accept()) {
                    var in = client.getInputStream();
                    var out = client.getOutputStream();
                    var header = new java.io.ByteArrayOutputStream();
                    var chunk = new byte[8192];
                    int n;
                    while ((n = in.read(chunk)) != -1 && header.size() < 4096) {
                        header.write(chunk, 0, n);
                        if (header.toString(StandardCharsets.UTF_8).contains("\r\n\r\n")) {
                            break;
                        }
                    }
                    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                    out.write("eof-body".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    // the close happens when the try-with-resources ends
                } catch (IOException ignored) {
                    // closed
                }
            });
            try {
                var client = new HttpClient(config(READ_BUDGET));
                var response = client.send("127.0.0.1", server.getLocalPort(),
                        HttpRequest.of(HttpMethod.GET, "/x"));
                assertThat(response.getStatus().code()).isEqualTo(200);
                assertThat(response.getBodyAsString()).isEqualTo("eof-body");
            } finally {
                thread.interrupt();
            }
        }
    }

    @Test
    void testStalledServerFailsWithTimeout() throws Exception {
        // A peer that accepts and then stays silent: the exchange must
        // fail on the read budget, not hang.
        try (var server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            var thread = Thread.ofVirtual().start(() -> {
                try (var client = server.accept()) {
                    Thread.sleep(15_000); // outlive the client's budget
                } catch (InterruptedException ignored) {
                    // peer torn down
                } catch (IOException ignored) {
                    // peer torn down
                }
            });
            try {
                var client = new HttpClient(config(Duration.ofSeconds(2)));
                assertThatThrownBy(() -> client.send("127.0.0.1", server.getLocalPort(),
                        HttpRequest.of(HttpMethod.GET, "/x")))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("within");
            } finally {
                thread.interrupt();
            }
        }
    }

    @Test
    void testConnectRefusedFailsFast() {
        try (var closed = new ServerSocket()) {
            closed.setReuseAddress(true);
            closed.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = closed.getLocalPort();
            closed.close();

            var client = new HttpClient(config(Duration.ofSeconds(2)));
            assertThatThrownBy(() -> client.send("127.0.0.1", port,
                    HttpRequest.of(HttpMethod.GET, "/x")))
                    .isInstanceOf(IOException.class);
        } catch (IOException e) {
            throw new AssertionError("test setup failed", e);
        }
    }

    @Test
    void testSendAsyncCompletesWithTheResponse() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "async-ok"));
        host.start();
        try {
            var client = new HttpClient(config(READ_BUDGET));
            var response = client.sendAsync("127.0.0.1", host.getPort(),
                    HttpRequest.of(HttpMethod.GET, "/x"))
                    // the latch must outlast the client's own read budget
                    // (the D-39 90 s-over-30 s shape), or it masks a
                    // legitimate client-side timeout as a test timeout
                    .get(90, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(response.getBodyAsString()).isEqualTo("async-ok");
        } finally {
            host.close();
        }
    }
}
