package ssg.legoflow.http.proxy.demo;

import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.ProxyHandler;
import ssg.legoflow.http.proxy.reverse.*;
import ssg.legoflow.http.server.HttpServerHost;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Reverse proxy demo — the REAL loopback chain:
 *
 * <pre>
 *   lego HttpClient ──▶ lego HttpServerHost (ProxyHandler) ──lego HttpClient──▶ lego HttpServerHost backends
 * </pre>
 *
 * <p>The proxy edge is the base http module's socket host running the
 * http-proxy module's {@link ProxyHandler} — the "proxy functionality
 * on base http" wiring. The backend leg is the lego
 * {@code HttpClient}, so the whole chain runs on the same exchange
 * core. Two real backends round-robin under the catch-all route; a
 * POST body round-trips; and the health gate is demonstrated live
 * (both backends marked unhealthy → 503).</p>
 *
 * @since 0.1.0
 */
public class ReverseProxyDemo implements AutoCloseable {

    private final HttpServerHost backend1;
    private final HttpServerHost backend2;
    private final HttpServerHost proxyHost;
    private final ReverseProxy proxy;
    private final HttpClient client;
    private final BackendServer backend1Server;
    private final BackendServer backend2Server;

    /**
     * Builds the chain: two lego backend servers, the reverse proxy
     * (catch-all round-robin route) on its own socket, and the lego
     * client that drives the chain.
     *
     * @throws IOException if a server bind fails
     * @since 0.1.0
     */
    public ReverseProxyDemo() throws IOException {
        backend1 = new HttpServerHost("127.0.0.1", 0, backendHandler("backend-1"));
        backend2 = new HttpServerHost("127.0.0.1", 0, backendHandler("backend-2"));
        backend1.start();
        backend2.start();

        var config = new ReverseProxyConfig();
        config.setProxyName("demo-reverse-proxy");
        proxy = new ReverseProxy(config);
        backend1Server = new BackendServer("127.0.0.1", backend1.getPort());
        backend2Server = new BackendServer("127.0.0.1", backend2.getPort());
        proxy.addRoute(new ProxyRoute("/", List.of(backend1Server, backend2Server),
                new RoundRobinBalancer(), false));

        proxyHost = new HttpServerHost("127.0.0.1", 0, ProxyHandler.forReverseProxy(proxy));
        proxyHost.start();

        client = new HttpClient(new ClientConfig(StandardProfiles.clientMinimal()));
    }

    private static HttpRequestHandler backendHandler(String name) {
        return (ctx, request) -> {
            if (request.getMethod() == HttpMethod.POST) {
                var body = request.getBody();
                var bytes = new byte[body.remaining()];
                body.duplicate().get(bytes);
                return HttpResponse.of(HttpStatus.OK,
                        name + "-echo " + new String(bytes, StandardCharsets.UTF_8));
            }
            return HttpResponse.of(HttpStatus.OK, name + " " + request.getUri());
        };
    }

    /**
     * Runs the demo: round-robin across both backends, a POST body
     * round-trip, and the health gate (all backends unhealthy → 503).
     *
     * @return the results summary
     * @throws IOException if an exchange fails
     * @since 0.1.0
     */
    public String run() throws IOException {
        var sb = new StringBuilder();

        // 1. Round-robin: four requests must hit BOTH backends
        var seen = new java.util.HashSet<String>();
        for (int i = 0; i < 4; i++) {
            var request = HttpRequest.of(HttpMethod.GET, "/");
            var response = client.send("127.0.0.1", proxyHost.getPort(), request);
            var body = response.getBodyAsString();
            seen.add(body);
            sb.append("GET / -> ").append(response.getStatus().code()).append(" body=").append(body)
                    .append("\n");
        }
        sb.append("Backends seen: ").append(seen).append("\n");

        // 2. POST body round-trip
        var post = HttpRequest.of(HttpMethod.POST, "/echo");
        post.setBody(ByteBuffer.wrap("hello-backends".getBytes(StandardCharsets.UTF_8)));
        var postResp = client.send("127.0.0.1", proxyHost.getPort(), post);
        sb.append("POST /echo -> ").append(postResp.getStatus().code())
                .append(" body=").append(postResp.getBodyAsString()).append("\n");

        // 3. Health gate: both backends unhealthy -> 503
        backend1Server.setHealthy(false);
        backend2Server.setHealthy(false);
        var denied = HttpRequest.of(HttpMethod.GET, "/");
        var deniedResp = client.send("127.0.0.1", proxyHost.getPort(), denied);
        sb.append("GET / (all unhealthy) -> ").append(deniedResp.getStatus().code()).append("\n");
        backend1Server.setHealthy(true);
        backend2Server.setHealthy(true);

        sb.append("Total requests: ").append(proxy.getRequestCount()).append("\n");
        return sb.toString();
    }

    /**
     * Returns the reverse proxy instance.
     *
     * @return the proxy
     * @since 0.1.0
     */
    public ReverseProxy getProxy() {
        return proxy;
    }

    /**
     * Returns the proxy edge's bound port.
     *
     * @return the port
     * @since 0.1.0
     */
    public int getProxyPort() {
        return proxyHost.getPort();
    }

    /**
     * Sends a request through the proxy edge.
     *
     * @param path the request path (origin form)
     * @return the response
     * @throws IOException if the exchange fails
     * @since 0.1.0
     */
    public HttpResponse send(String path) throws IOException {
        return client.send("127.0.0.1", proxyHost.getPort(),
                HttpRequest.of(HttpMethod.GET, path));
    }

    @Override
    public void close() {
        proxyHost.close();
        proxy.close();
        backend1.close();
        backend2.close();
    }
}
