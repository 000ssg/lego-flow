package ssg.legoflow.http.proxy;

import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.reverse.*;
import ssg.legoflow.http.server.HttpServerHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test of the COMBINED http ↔ http-proxy wiring, reverse
 * direction: the base http module's socket host runs the http-proxy
 * module's {@link ProxyHandler}, and the proxy's backend leg is the
 * lego {@link HttpClient} — the whole chain (client → proxy edge →
 * backend) runs on the same exchange core over real loopback sockets.
 *
 * <p>No forwarder seam anywhere in this class: every assertion rides
 * the real backend leg.</p>
 */
class ReverseProxyChainIntegrationTest {

    private HttpServerHost backend1;
    private HttpServerHost backend2;
    private HttpServerHost proxyEdge;
    private ReverseProxy proxy;
    private BackendServer backend1Server;
    private BackendServer backend2Server;
    private HttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        backend1 = startBackend("backend-1");
        backend2 = startBackend("backend-2");

        var config = new ReverseProxyConfig();
        config.setProxyName("chain-integration");
        proxy = new ReverseProxy(config);
        backend1Server = new BackendServer("127.0.0.1", backend1.getPort());
        backend2Server = new BackendServer("127.0.0.1", backend2.getPort());
        // Round-robin across both live backends, /api prefix stripped
        proxy.addRoute(new ProxyRoute("/api",
                List.of(backend1Server, backend2Server),
                new RoundRobinBalancer(), true));

        // The "proxy functionality on base http" wiring
        proxyEdge = new HttpServerHost("127.0.0.1", 0, ProxyHandler.forReverseProxy(proxy));
        proxyEdge.start();

        client = new HttpClient(new ClientConfig(StandardProfiles.clientMinimal()));
    }

    @AfterEach
    void tearDown() {
        proxyEdge.close();
        proxy.close();
        backend1.close();
        backend2.close();
    }

    private static HttpServerHost startBackend(String marker) throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0, (ctx, request) -> {
            if (request.getBody() != null && request.getBody().hasRemaining()) {
                var body = request.getBody();
                var bytes = new byte[body.remaining()];
                body.duplicate().get(bytes);
                return HttpResponse.of(HttpStatus.OK, marker + " " + request.getUri()
                        + " body=" + new String(bytes, StandardCharsets.UTF_8));
            }
            return HttpResponse.of(HttpStatus.OK, marker + " " + request.getUri());
        });
        host.start();
        return host;
    }

    @Test
    void testGetThroughProxyEdge() throws Exception {
        // When a lego client requests through the proxy edge
        var response = client.send("127.0.0.1", proxyEdge.getPort(),
                HttpRequest.of(HttpMethod.GET, "/api/users"));
        // Then a live backend answered (the /api prefix was stripped)
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString())
                .isIn("backend-1 /users", "backend-2 /users");
    }

    @Test
    void testRoundRobinServesBothBackends() throws Exception {
        // When four requests ride the catch route
        var seen = new java.util.HashSet<String>();
        for (int i = 0; i < 4; i++) {
            var response = client.send("127.0.0.1", proxyEdge.getPort(),
                    HttpRequest.of(HttpMethod.GET, "/api/x"));
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            seen.add(response.getBodyAsString());
        }
        // Then both live backends answered (round-robin, real I/O)
        assertThat(seen).hasSize(2);
    }

    @Test
    void testPostBodyThroughChain() throws Exception {
        // When a POST with a body rides the chain
        var request = HttpRequest.of(HttpMethod.POST, "/api/echo");
        request.setBody(ByteBuffer.wrap("chain-body".getBytes(StandardCharsets.UTF_8)));
        var response = client.send("127.0.0.1", proxyEdge.getPort(), request);
        // Then a live backend answered with the body it received
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).startsWith("backend-")
                .contains("/echo")
                .contains("body=chain-body");
    }

    @Test
    void testNoRouteIs404() throws Exception {
        // When the path matches no route
        var response = client.send("127.0.0.1", proxyEdge.getPort(),
                HttpRequest.of(HttpMethod.GET, "/unknown"));
        // Then the proxy edge answers 404 without touching a backend
        assertThat(response.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void testAllBackendsUnhealthyIs503() throws Exception {
        // When both backends are marked unhealthy
        backend1Server.setHealthy(false);
        backend2Server.setHealthy(false);
        var response = client.send("127.0.0.1", proxyEdge.getPort(),
                HttpRequest.of(HttpMethod.GET, "/api/users"));
        // Then the route has no healthy backend → 503
        assertThat(response.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
