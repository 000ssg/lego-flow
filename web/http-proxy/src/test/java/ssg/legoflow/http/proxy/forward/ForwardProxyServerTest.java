package ssg.legoflow.http.proxy.forward;

import ssg.legoflow.http.proxy.auth.BasicProxyAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Loopback E2E tests for {@link ForwardProxyServer}: the proxy on a real
 * socket, driven by raw-socket clients against a self-hosted origin.
 * These exercise the REAL upstream path (ForwardProxy → socket → origin),
 * which the handler-level tests cover only through an overridden
 * {@code simulateUpstreamRequest} mock.
 *
 * @since 0.1.0
 */
class ForwardProxyServerTest {

    private ForwardProxyServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    // --- plain HTTP forwarding -------------------------------------------------

    @Test
    void testPlainRequestIsForwardedToOrigin() throws Exception {
        try (var origin = new Origin(false)) {
            var proxy = newProxy("unit-test-proxy");
            server = startServer(proxy);

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/x HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n");

            assertThat(response).startsWith("HTTP/1.1 200 ");
            // header names serialize lowercase (RFC 7230 §3.2: case-insensitive)
            assertThat(response.toLowerCase())
                    .contains("via: 1.1 unit-test-proxy");
            assertThat(response).contains("origin-ok");
            // the origin must see ORIGIN-FORM (the proxy rewrote the
            // absolute-form request target to a path)
            assertThat(origin.requestLines()).containsExactly(
                    "GET /x HTTP/1.1");
        }
    }

    @Test
    void testUpstreamBodyAndHeadersPassThrough() throws Exception {
        try (var origin = new Origin(false)) {
            server = startServer(newProxy("pass-through"));

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/data HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n");

            assertThat(response.toLowerCase()).contains("content-type: application/json");
            assertThat(response).contains("origin-ok");
        }
    }

    @Test
    void testUnreachableUpstreamIs502() throws Exception {
        // a port that is closed (bound then released)
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        server = startServer(newProxy("error-proxy"));

        String response = requestViaProxy(server.getPort(),
                "GET http://127.0.0.1:" + closedPort + "/x HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + closedPort + "\r\n\r\n");

        assertThat(response).startsWith("HTTP/1.1 502 ");
    }

    // --- access control ---------------------------------------------------------

    @Test
    void testDeniedHostIsForbidden() throws Exception {
        try (var origin = new Origin(false)) {
            var config = new ForwardProxyConfig();
            config.setProxyName("deny-proxy");
            var proxy = new ForwardProxy(config,
                    ProxyAccessControl.allowHosts(Set.of("example.com")));
            server = startServer(proxy);

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/x HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n");

            assertThat(response).startsWith("HTTP/1.1 403 ");
            assertThat(origin.requestLines()).isEmpty(); // never reached the origin
        }
    }

    // --- proxy authentication ----------------------------------------------------

    @Test
    void testUnauthenticatedRequestGets407Challenge() throws Exception {
        try (var origin = new Origin(false)) {
            var proxy = authedProxy();
            server = startServer(proxy);

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/x HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n");

            assertThat(response).startsWith("HTTP/1.1 407 ");
            // header names serialize lowercase (RFC 7230 §3.2: case-insensitive)
            assertThat(response.toLowerCase())
                    .contains("proxy-authenticate: basic realm=\"unit\"");
            assertThat(origin.requestLines()).isEmpty();
        }
    }

    @Test
    void testAuthenticatedRequestPasses() throws Exception {
        try (var origin = new Origin(false)) {
            var proxy = authedProxy();
            server = startServer(proxy);

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/x HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n"
                            + "Proxy-Authorization: "
                            + BasicProxyAuth.encodeCredentials("user", "secret") + "\r\n\r\n");

            assertThat(response).startsWith("HTTP/1.1 200 ");
            assertThat(origin.requestLines()).containsExactly("GET /x HTTP/1.1");
        }
    }

    @Test
    void testWrongProxyPasswordGets407() throws Exception {
        try (var origin = new Origin(false)) {
            var proxy = authedProxy();
            server = startServer(proxy);

            String response = requestViaProxy(server.getPort(),
                    "GET http://127.0.0.1:" + origin.port() + "/x HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + origin.port() + "\r\n"
                            + "Proxy-Authorization: "
                            + BasicProxyAuth.encodeCredentials("user", "wrong") + "\r\n\r\n");

            assertThat(response).startsWith("HTTP/1.1 407 ");
            assertThat(origin.requestLines()).isEmpty();
        }
    }

    // --- CONNECT tunnel ------------------------------------------------------------

    @Test
    void testConnectRelaysBothDirections() throws Exception {
        try (var origin = new Origin(true)) {
            server = startServer(newProxy("tunnel-proxy"));

            try (var client = new Socket("127.0.0.1", server.getPort())) {
                client.setSoTimeout(30_000);
                var out = client.getOutputStream();
                var in = client.getInputStream();
                out.write(("CONNECT 127.0.0.1:" + origin.port() + " HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String established = readUntilHeaderEnd(in);
                assertThat(established).startsWith("HTTP/1.1 200 Connection Established");

                // client -> server direction
                byte[] ping = "PING-123\r\n".getBytes(StandardCharsets.US_ASCII);
                out.write(ping);
                out.flush();
                byte[] echoed = readBytes(in, ping.length);
                assertThat(echoed).isEqualTo(ping);
            }
            assertThat(server.getTunnelCount()).isEqualTo(1);
        }
    }

    @Test
    void testConnectToDeniedHostIsForbidden() throws Exception {
        try (var origin = new Origin(true)) {
            var config = new ForwardProxyConfig();
            config.setProxyName("tunnel-deny");
            var proxy = new ForwardProxy(config,
                    ProxyAccessControl.allowHosts(Set.of("example.com")));
            server = startServer(proxy);

            try (var client = new Socket("127.0.0.1", server.getPort())) {
                client.setSoTimeout(30_000);
                var out = client.getOutputStream();
                var in = client.getInputStream();
                out.write(("CONNECT 127.0.0.1:" + origin.port() + " HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + origin.port() + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String response = readUntilHeaderEnd(in);
                assertThat(response).startsWith("HTTP/1.1 403 ");
            }
            assertThat(server.getTunnelCount()).isZero();
        }
    }

    @Test
    void testConnectToUnreachableUpstreamIs502() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        server = startServer(newProxy("tunnel-error"));

        try (var client = new Socket("127.0.0.1", server.getPort())) {
            client.setSoTimeout(30_000);
            var out = client.getOutputStream();
            var in = client.getInputStream();
            out.write(("CONNECT 127.0.0.1:" + closedPort + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + closedPort + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String response = readUntilHeaderEnd(in);
            assertThat(response).startsWith("HTTP/1.1 502 ");
        }
        assertThat(server.getTunnelCount()).isZero();
    }

    // --- helpers -------------------------------------------------------------------

    private static ForwardProxy newProxy(String name) {
        var config = new ForwardProxyConfig();
        config.setProxyName(name);
        return new ForwardProxy(config);
    }

    private static ForwardProxy authedProxy() {
        var config = new ForwardProxyConfig();
        config.setProxyName("auth-proxy");
        config.setAuthRequired(true);
        var proxy = new ForwardProxy(config);
        var auth = new BasicProxyAuth("unit");
        auth.addUser("user", "secret");
        proxy.setAuthenticator(auth);
        return proxy;
    }

    private static ForwardProxyServer startServer(ForwardProxy proxy) throws IOException {
        var server = new ForwardProxyServer(proxy, "127.0.0.1", 0);
        server.start();
        return server;
    }

    /**
     * Sends a request to the proxy over a fresh connection and reads the
     * whole response (the server answers {@code Connection: close}).
     */
    private static String requestViaProxy(int proxyPort, String rawRequest) throws IOException {
        try (var client = new Socket("127.0.0.1", proxyPort)) {
            client.setSoTimeout(30_000);
            var out = client.getOutputStream();
            var in = client.getInputStream();
            out.write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return readToEnd(in);
        }
    }

    private static String readToEnd(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String readUntilHeaderEnd(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (true) {
            int read = in.read(buffer);
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
            String soFar = out.toString(StandardCharsets.ISO_8859_1);
            if (soFar.contains("\r\n\r\n")) {
                break;
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readBytes(InputStream in, int count) throws IOException {
        byte[] result = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = in.read(result, offset, count - offset);
            if (read == -1) {
                break;
            }
            offset += read;
        }
        if (offset < count) {
            throw new IOException("Expected " + count + " bytes, got " + offset);
        }
        return result;
    }

    /**
     * Self-hosted origin: either answers every request with a canned
     * 200 (recording the request lines) or echoes raw bytes (CONNECT
     * relay direction tests).
     */
    private static final class Origin implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final boolean echo;
        private final List<String> requestLines = new CopyOnWriteArrayList<>();

        static final byte[] CANNED_RESPONSE = (
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: 9\r\n"
                        + "\r\n"
                        + "origin-ok").getBytes(StandardCharsets.UTF_8);

        Origin(boolean echo) throws IOException {
            this.echo = echo;
            serverSocket = new ServerSocket(0);
            Thread.ofVirtual().name("origin").start(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        var socket = serverSocket.accept();
                        Thread.ofVirtual().start(() -> handle(socket));
                    } catch (IOException e) {
                        return; // server socket closed
                    }
                }
            });
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        List<String> requestLines() {
            return List.copyOf(requestLines);
        }

        private void handle(Socket socket) {
            try {
                socket.setSoTimeout(30_000);
                var in = socket.getInputStream();
                var out = socket.getOutputStream();
                if (echo) {
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                    return;
                }
                // canned response: read the request line, answer, close
                String line = readLine(in);
                if (line != null) {
                    requestLines.add(line);
                }
                out.write(CANNED_RESPONSE);
                out.flush();
            } catch (IOException ignored) {
                // client closed the connection
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        }

        private static String readLine(InputStream in) throws IOException {
            var out = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                out.write(b);
            }
            if (b == -1) {
                return null;
            }
            String line = out.toString(StandardCharsets.US_ASCII);
            return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }
    }
}
