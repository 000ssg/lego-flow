package ssg.legoflow.http.proxy;

import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.auth.BasicProxyAuth;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.forward.ForwardProxyServer;
import ssg.legoflow.http.proxy.forward.ProxyAccessControl;
import ssg.legoflow.http.server.HttpServerHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test of the COMBINED http ↔ http-proxy wiring, forward
 * direction: the lego {@link HttpClient} speaks the forward-proxy
 * contract (absolute-URI request line, RFC 7230 §5.1.2) to the
 * {@link ForwardProxyServer}, whose upstream leg is itself the lego
 * client — the whole chain (client → proxy → origin) runs on the same
 * exchange core over real loopback sockets.
 *
 * <p>No upstream seam override anywhere in this class: the 502 test
 * hits a genuine connection refusal, and the 407 test rides the real
 * RFC 7235 proxy-auth exchange.</p>
 */
class ForwardProxyChainIntegrationTest {

    private HttpServerHost origin;
    private ForwardProxyServer proxyServer;
    private HttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        origin = startOrigin();
        var config = new ForwardProxyConfig();
        config.setProxyName("chain-integration-forward");
        proxyServer = startProxyServer(new ForwardProxy(config,
                ProxyAccessControl.allowHosts(Set.of("127.0.0.1"))));
        client = new HttpClient(new ClientConfig(StandardProfiles.clientMinimal()));
    }

    @AfterEach
    void tearDown() {
        proxyServer.getProxy().close();
        proxyServer.close();
        origin.close();
    }

    private static HttpServerHost startOrigin() throws Exception {
        var host = new HttpServerHost("127.0.0.1", 0, (ctx, request) -> {
            if (request.getBody() != null && request.getBody().hasRemaining()) {
                var body = request.getBody();
                var bytes = new byte[body.remaining()];
                body.duplicate().get(bytes);
                return HttpResponse.of(HttpStatus.OK, "origin echo "
                        + new String(bytes, StandardCharsets.UTF_8));
            }
            return HttpResponse.of(HttpStatus.OK, "origin " + request.getUri());
        });
        host.start();
        return host;
    }

    private static ForwardProxyServer startProxyServer(ForwardProxy proxy) throws Exception {
        var server = new ForwardProxyServer(proxy, "127.0.0.1", 0);
        server.start();
        return server;
    }

    private HttpResponse sendAbsolute(String absoluteUri) throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, absoluteUri);
        request.getHeaders().set(HttpHeaders.HOST,
                java.net.URI.create(absoluteUri).getAuthority());
        return client.send("127.0.0.1", proxyServer.getPort(), request);
    }

    @Test
    void testGetThroughServerChain() throws Exception {
        // When a lego client sends an absolute-form request to the proxy server
        var response = sendAbsolute("http://127.0.0.1:" + origin.getPort() + "/page");
        // Then the live origin answered through the real proxy chain
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("origin /page");
    }

    @Test
    void testPostBodyThroughServerChain() throws Exception {
        // When a POST with a body rides the chain
        var request = HttpRequest.of(HttpMethod.POST,
                "http://127.0.0.1:" + origin.getPort() + "/echo");
        request.getHeaders().set(HttpHeaders.HOST, "127.0.0.1:" + origin.getPort());
        request.setBody(ByteBuffer.wrap("forward-body".getBytes(StandardCharsets.UTF_8)));
        var response = client.send("127.0.0.1", proxyServer.getPort(), request);
        // Then the origin echoed the body through the proxy
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("origin echo forward-body");
    }

    @Test
    void testDeadUpstreamIs502() throws Exception {
        // Given a port that nothing listens on
        int deadPort;
        try (var s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        // When the chain is pointed at it
        var response = sendAbsolute("http://127.0.0.1:" + deadPort + "/x");
        // Then the REAL leg's connection refusal maps to 502 Bad Gateway
        assertThat(response.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void testAuthChallengeThenSuccess() throws Exception {
        // Given a proxy with Basic proxy auth required
        var auth = new BasicProxyAuth("chain-realm");
        auth.addUser("demo", "s3cret");
        var config = new ForwardProxyConfig();
        config.setProxyName("chain-auth-forward");
        config.setAuthRequired(true);
        var proxy = new ForwardProxy(config, ProxyAccessControl.allowHosts(Set.of("127.0.0.1")));
        proxy.setAuthenticator(auth);
        var server = new ForwardProxyServer(proxy, "127.0.0.1", 0);
        server.start();
        try {
            var uri = "http://127.0.0.1:" + origin.getPort() + "/protected";

            // When the first request carries no Proxy-Authorization
            var challenge = sendVia(server, uri);
            // Then 407 with the Basic challenge
            assertThat(challenge.getStatus()).isEqualTo(HttpStatus.PROXY_AUTHENTICATION_REQUIRED);
            assertThat(challenge.getHeaders().get(ProxyHeaders.PROXY_AUTHENTICATE))
                    .isEqualTo("Basic realm=\"chain-realm\"");

            // When the retry carries the Basic credentials
            var authorized = sendViaWithAuth(server, uri,
                    BasicProxyAuth.encodeCredentials("demo", "s3cret"));
            // Then the chain reaches the live origin
            assertThat(authorized.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(authorized.getBodyAsString()).isEqualTo("origin /protected");
        } finally {
            proxy.close();
            server.close();
        }
    }

    private HttpResponse sendVia(ForwardProxyServer server, String uri) throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, uri);
        request.getHeaders().set(HttpHeaders.HOST, java.net.URI.create(uri).getAuthority());
        return client.send("127.0.0.1", server.getPort(), request);
    }

    private HttpResponse sendViaWithAuth(ForwardProxyServer server, String uri, String authValue)
            throws Exception {
        var request = HttpRequest.of(HttpMethod.GET, uri);
        request.getHeaders().set(HttpHeaders.HOST, java.net.URI.create(uri).getAuthority());
        request.getHeaders().set(ProxyHeaders.PROXY_AUTHORIZATION, authValue);
        return client.send("127.0.0.1", server.getPort(), request);
    }
}
