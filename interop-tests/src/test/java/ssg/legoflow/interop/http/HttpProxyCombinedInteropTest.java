package ssg.legoflow.interop.http;

import org.junit.jupiter.api.*;
import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.ProxyHandler;
import ssg.legoflow.http.proxy.ProxyHeaders;
import ssg.legoflow.http.proxy.auth.BasicProxyAuth;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.forward.ForwardProxyServer;
import ssg.legoflow.http.proxy.forward.ProxyAccessControl;
import ssg.legoflow.http.proxy.reverse.BackendServer;
import ssg.legoflow.http.proxy.reverse.ProxyRoute;
import ssg.legoflow.http.proxy.reverse.ReverseProxy;
import ssg.legoflow.http.proxy.reverse.ReverseProxyConfig;
import ssg.legoflow.http.server.HttpServerHost;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test of the COMBINED http ↔ http-proxy wiring with
 * nginx as the origin: the lego-flow {@link HttpClient} (the http
 * module's socket-branch client) drives the http-proxy module's
 * servers — the whole chain runs on lego components end-to-end, with
 * nginx as the reference origin that pins the wire behavior.
 *
 * <p><b>Reference:</b> nginx 1.27 (origin). The lego proxy runs on an
 * ephemeral 127.0.0.1 port; the origin is the group's nginx service on
 * 8080. The sibling {@link HttpProxyInteropTest} covers the reverse
 * role split (curl client → lego proxy); this class covers the lego
 * client → lego proxy direction the sibling cannot reach.</p>
 *
 * <p>Forward chain: lego client → {@link ForwardProxyServer} → nginx
 * (absolute-form request line per RFC 7230 §5.1.2, origin-form
 * rewriting, body pass-through, the 407 Proxy-Authenticate exchange
 * per RFC 7235 §4.3-4.4, 502 on a dead upstream through the REAL
 * lego-HttpClient leg, 403 allow-list denial).</p>
 *
 * <p>Reverse chain: lego client → lego {@link HttpServerHost} running
 * the {@link ProxyHandler} edge → nginx backend (the "proxy
 * functionality on base http" wiring), including the 503 all-backends
 * unhealthy gate.</p>
 *
 * @since 0.2.0
 */
@Tag("interop-web")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HttpProxyCombinedInteropTest {

    private static final String ORIGIN_HOST = "127.0.0.1";
    private static final int ORIGIN_PORT = Integer.getInteger("interop.nginx.port", 8080);
    private static final Duration BUDGET = Duration.ofSeconds(30);

    @BeforeAll
    void awaitOrigin() throws Exception {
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
            } catch (java.io.IOException e) {
                last = "unreachable: " + e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("nginx origin not ready on " + ORIGIN_HOST + ":"
                + ORIGIN_PORT + " within 30 s (" + last + "). Start it with: "
                + "docker compose -f interop-tests/docker-compose.web.yml up -d");
    }

    // --- forward chain: lego client → ForwardProxyServer → nginx ----------------

    @Test
    void testLegoClientGetThroughLegoForwardProxy() throws Exception {
        try (var proxy = startForwardProxy("lego-combined-forward", false, null)) {
            var response = sendAbsolute(proxy.getPort(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health");

            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString()).contains("\"status\":\"ok\"");
            // RFC 7230 §5.7.1 — the proxy announces itself on the response
            assertThat(response.getHeaders().get("via"))
                    .contains("1.1 lego-combined-forward");
        }
    }

    @Test
    void testLegoClientRequestIsRewrittenToOriginForm() throws Exception {
        // nginx /echo answers "$request_method $uri" — the proxy must
        // present the request in ORIGIN FORM, not the absolute form the
        // lego client sent
        try (var proxy = startForwardProxy("lego-combined-forward", false, null)) {
            var response = sendAbsolute(proxy.getPort(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/echo");

            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString().trim()).isEqualTo("GET /echo");
        }
    }

    @Test
    void testLegoClientBodyPassThrough() throws Exception {
        // nginx /api/data answers a fixed JSON document — exact bytes
        // must survive the lego client → lego proxy → nginx hop
        try (var proxy = startForwardProxy("lego-combined-forward", false, null)) {
            var response = sendAbsolute(proxy.getPort(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/api/data");

            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString())
                    .isEqualTo("{\"message\":\"Hello from nginx\",\"framework\":\"lego-flow-interop\"}");
            assertThat(response.getHeaders().get("content-type")).contains("application/json");
        }
    }

    @Test
    void testLegoClientPostThroughChain() throws Exception {
        try (var proxy = startForwardProxy("lego-combined-forward", false, null)) {
            var request = HttpRequest.of(HttpMethod.POST,
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/echo");
            request.getHeaders().set(HttpHeaders.HOST,
                    ORIGIN_HOST + ":" + ORIGIN_PORT);
            request.setBody(ByteBuffer.wrap("combined-body".getBytes(StandardCharsets.UTF_8)));
            var response = newLegoClient().send(ORIGIN_HOST, proxy.getPort(), request);

            // nginx echoes the method + uri; the body reached it
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString().trim()).isEqualTo("POST /echo");
        }
    }

    @Test
    void testLegoClientUnauthorizedGets407ThenPasses() throws Exception {
        var auth = new BasicProxyAuth("lego-interop");
        auth.addUser("interopuser", "interoppass");
        try (var proxy = startForwardProxy("lego-combined-auth", true, auth)) {
            var uri = "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health";

            // first request: the RFC 7235 challenge
            var challenge = sendAbsolute(proxy.getPort(), uri);
            assertThat(challenge.getStatus()).isEqualTo(HttpStatus.PROXY_AUTHENTICATION_REQUIRED);
            assertThat(challenge.getHeaders().get(ProxyHeaders.PROXY_AUTHENTICATE))
                    .isEqualTo("Basic realm=\"lego-interop\"");

            // retry with the credentials: the chain reaches nginx
            var authorized = sendAbsoluteWithAuth(proxy.getPort(), uri,
                    BasicProxyAuth.encodeCredentials("interopuser", "interoppass"));
            assertThat(authorized.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(authorized.getBodyAsString()).contains("\"status\":\"ok\"");
        }
    }

    @Test
    void testLegoClientDeadUpstreamIs502() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        try (var proxy = startForwardProxy("lego-combined-forward", false, null)) {
            var response = sendAbsolute(proxy.getPort(),
                    "http://" + ORIGIN_HOST + ":" + closedPort + "/x");

            // the REAL lego-HttpClient leg hits a connection refusal → 502
            assertThat(response.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
        }
    }

    @Test
    void testLegoClientDeniedHostIs403() throws Exception {
        var config = new ForwardProxyConfig();
        config.setProxyName("lego-combined-deny");
        config.setAddViaHeader(true);
        config.setConnectionTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        var server = new ForwardProxyServer(new ForwardProxy(config,
                ProxyAccessControl.allowHosts(java.util.Set.of("example.com"))), ORIGIN_HOST, 0);
        server.start();
        try {
            var response = sendAbsolute(server.getPort(),
                    "http://" + ORIGIN_HOST + ":" + ORIGIN_PORT + "/health");

            assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        } finally {
            server.close();
        }
    }

    // --- reverse chain: lego client → ProxyHandler edge → nginx -----------------

    @Test
    void testLegoClientThroughLegoReverseEdge() throws Exception {
        try (var rig = startReverseEdge("lego-combined-reverse")) {
            var response = newLegoClient().send(ORIGIN_HOST, rig.port(),
                    HttpRequest.of(HttpMethod.GET, "/api/data"));

            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString())
                    .isEqualTo("{\"message\":\"Hello from nginx\",\"framework\":\"lego-flow-interop\"}");
        }
    }

    @Test
    void testLegoClientReverseEdge503WhenBackendUnhealthy() throws Exception {
        try (var rig = startReverseEdge("lego-combined-reverse")) {
            rig.backend().setHealthy(false);
            var response = newLegoClient().send(ORIGIN_HOST, rig.port(),
                    HttpRequest.of(HttpMethod.GET, "/health"));

            assertThat(response.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    // --- helpers -----------------------------------------------------------------

    private static HttpClient newLegoClient() {
        var config = new ClientConfig(StandardProfiles.clientMinimal());
        config.setConnectTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        return new HttpClient(config);
    }

    private HttpResponse sendAbsolute(int proxyPort, String absoluteUri) throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, absoluteUri);
        request.getHeaders().set(HttpHeaders.HOST,
                java.net.URI.create(absoluteUri).getAuthority());
        return newLegoClient().send(ORIGIN_HOST, proxyPort, request);
    }

    private HttpResponse sendAbsoluteWithAuth(int proxyPort, String absoluteUri, String authValue)
            throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, absoluteUri);
        request.getHeaders().set(HttpHeaders.HOST,
                java.net.URI.create(absoluteUri).getAuthority());
        request.getHeaders().set(ProxyHeaders.PROXY_AUTHORIZATION, authValue);
        return newLegoClient().send(ORIGIN_HOST, proxyPort, request);
    }

    private ForwardProxyServer startForwardProxy(String name, boolean authRequired,
                                                  BasicProxyAuth auth) throws Exception {
        var config = new ForwardProxyConfig();
        config.setProxyName(name);
        config.setAddViaHeader(true);
        config.setAuthRequired(authRequired);
        config.setConnectionTimeout(Duration.ofSeconds(10));
        config.setReadTimeout(Duration.ofSeconds(30));
        var proxy = new ForwardProxy(config,
                ProxyAccessControl.allowHosts(java.util.Set.of(ORIGIN_HOST)));
        if (auth != null) {
            proxy.setAuthenticator(auth);
        }
        var server = new ForwardProxyServer(proxy, ORIGIN_HOST, 0);
        server.start();
        return server;
    }

    private record ReverseEdgeRig(HttpServerHost edge, BackendServer backend)
            implements AutoCloseable {
        int port() {
            return edge.getPort();
        }

        @Override
        public void close() {
            edge.close();
        }
    }

    private ReverseEdgeRig startReverseEdge(String name) throws Exception {
        var config = new ReverseProxyConfig();
        config.setProxyName(name);
        var proxy = new ReverseProxy(config);
        var backend = new BackendServer(ORIGIN_HOST, ORIGIN_PORT);
        proxy.addRoute(new ProxyRoute("/", List.of(backend),
                new ssg.legoflow.http.proxy.reverse.RoundRobinBalancer(), false));
        var edge = new HttpServerHost(ORIGIN_HOST, 0, ProxyHandler.forReverseProxy(proxy));
        edge.start();
        return new ReverseEdgeRig(edge, backend);
    }

    private static String readAll(java.io.InputStream in) throws java.io.IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
