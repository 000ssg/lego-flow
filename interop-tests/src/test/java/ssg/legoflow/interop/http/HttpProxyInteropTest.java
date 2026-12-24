package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.proxy.auth.BasicProxyAuth;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.forward.ForwardProxyServer;
import ssg.legoflow.http.proxy.forward.ProxyAccessControl;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow HTTP forward proxy (a real socket-bound
 * {@link ForwardProxyServer}) driven by the reference client <b>curl</b>
 * with nginx as the origin server.
 *
 * <p><b>Reference:</b> curl 8.x (RFC 7230/7231/7235 proxy client) +
 * nginx 1.27 (origin). The proxy runs on an ephemeral 127.0.0.1 port;
 * the origin is the group's nginx service on 8080.</p>
 *
 * <p>Verified live: absolute-form request forwarding (the proxy rewrites
 * to origin form), body/header pass-through, the {@code Via} header on
 * the response, the 407 Proxy-Authenticate challenge and the
 * Proxy-Authorization round trip (RFC 7235 §4.3-4.4, RFC 7617 Basic),
 * allow-list denial (403), unreachable upstream (502), and the CONNECT
 * tunnel (RFC 7231 §4.3.6) — the bidirectional byte relay is driven with
 * a raw socket through to the live nginx origin.</p>
 *
 * @since 0.2.0
 */
@Tag("interop-web")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HttpProxyInteropTest {

    private static final String ORIGIN_HOST = "127.0.0.1";
    private static final int ORIGIN_PORT = Integer.getInteger("interop.nginx.port", 8080);
    private static final Duration BUDGET = Duration.ofSeconds(30);

    @BeforeAll
    void awaitOrigin() throws Exception {
        // readiness: the nginx service of this compose group must answer
        long deadline = System.nanoTime() + BUDGET.toNanos();
        String last = "not reached";
        while (System.nanoTime() < deadline) {
            try {
                var proc = new ProcessBuilder(
                        "curl", "-s", "--max-time", "5",
                        "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health")
                        .redirectErrorStream(true).start();
                String body = readAll(proc.getInputStream());
                if (proc.waitFor(10, TimeUnit.SECONDS) && body.contains("\"status\":\"ok\"")) {
                    return;
                }
                last = "unhealthy: " + body;
            } catch (IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("nginx origin not ready on " + ORIGIN_HOST + ":"
                + ORIGIN_PORT + " within 30 s (" + last + "). Start it with: "
                + "docker compose -f interop-tests/docker-compose.web.yml up -d");
    }

    @Test
    void testForwardedRequestReachesNginx() throws Exception {
        try (var proxy = startProxy("lego-interop-proxy")) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health");

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).contains("\"status\":\"ok\"");
            // RFC 7230 §5.7.1 — the proxy announces itself on the response
            assertThat(result.headers().toLowerCase()).contains("via: 1.1 lego-interop-proxy");
        }
    }

    @Test
    void testRequestIsRewrittenToOriginForm() throws Exception {
        // the nginx /echo endpoint answers "$request_method $uri" — the
        // proxy must present the request in ORIGIN FORM (a path), not the
        // absolute form the client sent
        try (var proxy = startProxy("lego-interop-proxy")) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/echo");

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body().trim()).isEqualTo("GET /echo");
        }
    }

    @Test
    void testBodyAndContentTypePassThrough() throws Exception {
        try (var proxy = startProxy("lego-interop-proxy")) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/api/data");

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body())
                    .isEqualTo("{\"message\":\"Hello from nginx\",\"framework\":\"lego-flow-interop\"}");
            assertThat(result.headers().toLowerCase())
                    .contains("content-type: application/json");
        }
    }

    @Test
    void testUnauthenticatedRequestGets407Challenge() throws Exception {
        try (var proxy = startAuthedProxy()) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health");

            assertThat(result.status()).isEqualTo(407);
            assertThat(result.headers().toLowerCase())
                    .contains("proxy-authenticate: basic realm=\"lego-interop\"");
        }
    }

    @Test
    void testAuthenticatedRequestPasses() throws Exception {
        try (var proxy = startAuthedProxy()) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health",
                    "--proxy-user", "interopuser:interoppass");

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).contains("\"status\":\"ok\"");
        }
    }

    @Test
    void testWrongProxyPasswordGets407() throws Exception {
        try (var proxy = startAuthedProxy()) {
            // --proxy-user with a bad password must not pass
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health",
                    "--proxy-user", "interopuser:wrongpassword");

            assertThat(result.status()).isEqualTo(407);
            assertThat(result.headers().toLowerCase())
                    .contains("proxy-authenticate: basic realm=\"lego-interop\"");
        }
    }

    @Test
    void testDeniedHostIsForbidden() throws Exception {
        // an allow-listed proxy that does NOT include the origin host
        var config = new ForwardProxyConfig();
        config.setProxyName("lego-deny-proxy");
        var proxy = new ForwardProxy(config,
                ProxyAccessControl.allowHosts(Set.of("example.com")));
        var server = new ForwardProxyServer(proxy, ORIGIN_HOST, 0);
        server.start();
        try {
            CurlResult result = curl(server.getPort(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health");

            assertThat(result.status()).isEqualTo(403);
        } finally {
            server.close();
        }
    }

    @Test
    void testUnreachableUpstreamIs502() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        try (var proxy = startProxy("lego-interop-proxy")) {
            CurlResult result = curl(proxy.port(),
                    "http://" + ORIGIN_HOST + ":" + closedPort + "/x");

            assertThat(result.status()).isEqualTo(502);
        }
    }

    @Test
    void testConnectTunnelRelaysToNginx() throws Exception {
        try (var proxy = startProxy("lego-interop-proxy")) {
            try (var client = new Socket(ORIGIN_HOST, proxy.port())) {
                client.setSoTimeout((int) BUDGET.toMillis());
                var out = client.getOutputStream();
                var in = client.getInputStream();

                // RFC 7231 §4.3.6: request-target is the authority
                out.write(("CONNECT " + ORIGIN_HOST + ":" + ORIGIN_PORT + " HTTP/1.1\r\n"
                        + "Host: " + ORIGIN_HOST + ":" + ORIGIN_PORT + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String established = readUntilHeaderEnd(in);
                assertThat(established).startsWith("HTTP/1.1 200 Connection Established");

                // the tunnel must carry a real HTTP exchange to the live origin
                out.write(("GET /health HTTP/1.1\r\n"
                        + "Host: " + ORIGIN_HOST + ":" + ORIGIN_PORT + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String tunneled = readToEnd(in);

                assertThat(tunneled).startsWith("HTTP/1.1 200 ");
                assertThat(tunneled).contains("\"status\":\"ok\"");
            }
            assertThat(proxy.server().getTunnelCount()).isEqualTo(1);
        }
    }

    // --- helpers -----------------------------------------------------------------

    /**
     * Starts an allow-all forward proxy server on an ephemeral port.
     */
    private ProxyRig startProxy(String name) {
        var config = new ForwardProxyConfig();
        config.setProxyName(name);
        config.setConnectionTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        var server = new ForwardProxyServer(new ForwardProxy(config), ORIGIN_HOST, 0);
        try {
            server.start();
        } catch (IOException e) {
            throw new AssertionError("Failed to start the proxy server: " + e.getMessage(), e);
        }
        return new ProxyRig(server);
    }

    private ProxyRig startAuthedProxy() {
        var config = new ForwardProxyConfig();
        config.setProxyName("lego-auth-proxy");
        config.setAuthRequired(true);
        config.setConnectionTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        var proxy = new ForwardProxy(config);
        var auth = new BasicProxyAuth("lego-interop");
        auth.addUser("interopuser", "interoppass");
        proxy.setAuthenticator(auth);
        var server = new ForwardProxyServer(proxy, ORIGIN_HOST, 0);
        try {
            server.start();
        } catch (IOException e) {
            throw new AssertionError("Failed to start the proxy server: " + e.getMessage(), e);
        }
        return new ProxyRig(server);
    }

    /**
     * Runs one curl request through the proxy and captures status,
     * headers and body (headers via {@code -D -} on stdout, body to a
     * temp file, status via {@code -w}).
     */
    private static CurlResult curl(int proxyPort, String url, String... extraArgs) throws Exception {
        var bodyFile = java.nio.file.Files.createTempFile("proxy-interop", ".body");
        var cmd = new java.util.ArrayList<String>();
        cmd.add("curl");
        cmd.add("-sS");
        cmd.add("--max-time");
        cmd.add("30");
        cmd.add("-x");
        cmd.add("http://" + ORIGIN_HOST + ":" + proxyPort);
        cmd.add("-D");
        cmd.add("-");
        cmd.add("-o");
        cmd.add(bodyFile.toString());
        cmd.add("-w");
        cmd.add("%{http_code}");
        for (String arg : extraArgs) {
            cmd.add(arg);
        }
        cmd.add(url);
        try {
            var proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            String stdout = readAll(proc.getInputStream());
            String curlError = readAll(proc.getErrorStream());
            boolean exited = proc.waitFor(10, TimeUnit.SECONDS);
            if (!exited) {
                proc.destroyForcibly();
                throw new AssertionError("curl did not exit within the budget");
            }
            String body = java.nio.file.Files.exists(bodyFile)
                    ? java.nio.file.Files.readString(bodyFile, StandardCharsets.UTF_8).trim()
                    : "";
            int sep = stdout.lastIndexOf('\n');
            String statusCode = (sep >= 0 ? stdout.substring(sep + 1) : stdout).trim();
            String headers = sep >= 0 ? stdout.substring(0, sep) : stdout;
            if (statusCode.length() != 3) {
                throw new AssertionError("curl failed (rc=" + proc.exitValue()
                        + "): " + curlError + " | stdout: " + stdout);
            }
            return new CurlResult(Integer.parseInt(statusCode), headers, body);
        } finally {
            java.nio.file.Files.deleteIfExists(bodyFile);
        }
    }

    private static String readAll(InputStream in) throws IOException {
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
            if (out.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
                break;
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static String readToEnd(InputStream in) throws IOException {
        return readAll(in);
    }

    private record CurlResult(int status, String headers, String body) {
    }

    private record ProxyRig(ForwardProxyServer server) implements AutoCloseable {
        int port() {
            return server.getPort();
        }

        @Override
        public void close() {
            server.close();
        }
    }
}
