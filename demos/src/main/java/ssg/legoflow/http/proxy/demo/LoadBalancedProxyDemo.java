package ssg.legoflow.http.proxy.demo;

import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.reverse.*;
import ssg.legoflow.http.server.HttpServerHost;
import java.io.IOException;
import java.util.List;

/**
 * Load-balanced reverse proxy demo — REAL backends.
 *
 * <p>Demonstrates load balancing across three live lego backend
 * servers (round-robin with weights, least-connections) using the
 * real lego-HttpClient backend leg. The per-backend request counters
 * are the same production counters the proxy drives on every real
 * exchange; marking a backend unhealthy shifts the distribution away
 * from it, and all-unhealthy produces 503.</p>
 *
 * @since 0.1.0
 */
public class LoadBalancedProxyDemo implements AutoCloseable {

    private final HttpServerHost host1;
    private final HttpServerHost host2;
    private final HttpServerHost host3;
    private final ReverseProxy proxy;
    private final BackendServer backend1;
    private final BackendServer backend2;
    private final BackendServer backend3;

    /**
     * Creates the demo with three live backends and load balancing.
     *
     * @throws IOException if a server bind fails
     * @since 0.1.0
     */
    public LoadBalancedProxyDemo() throws IOException {
        host1 = startBackend("backend-1");
        host2 = startBackend("backend-2");
        host3 = startBackend("backend-3");

        var config = new ReverseProxyConfig();
        config.setProxyName("demo-lb-proxy");
        this.proxy = new ReverseProxy(config);

        backend1 = new BackendServer("127.0.0.1", host1.getPort(), 2);
        backend2 = new BackendServer("127.0.0.1", host2.getPort(), 1);
        backend3 = new BackendServer("127.0.0.1", host3.getPort(), 1);

        // Round-robin route for API (weighted)
        proxy.addRoute(new ProxyRoute("/api",
                List.of(backend1, backend2, backend3),
                new RoundRobinBalancer(), true));

        // Least-connections route for WebSocket
        proxy.addRoute(new ProxyRoute("/ws",
                List.of(backend1, backend2),
                new LeastConnectionsBalancer(), false));
    }

    private static HttpServerHost startBackend(String marker) throws IOException {
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, marker + " " + request.getUri()));
        host.start();
        return host;
    }

    /**
     * Runs the demo showing request distribution across the live
     * backends, then the distribution shift after one goes unhealthy.
     *
     * @return the results summary
     * @since 0.1.0
     */
    public String run() {
        var sb = new StringBuilder();

        // Send multiple API requests to see round-robin distribution
        for (int i = 0; i < 8; i++) {
            var req = HttpRequest.of(HttpMethod.GET, "/api/resource");
            var resp = proxy.handleRequest(req);
            sb.append("API request ").append(i + 1).append(" -> ").append(resp.getStatus().code())
                    .append(" body=").append(resp.getBodyAsString()).append("\n");
        }

        sb.append("\nBackend distribution:\n");
        sb.append("  backend-1: ").append(backend1.getTotalRequests()).append(" requests\n");
        sb.append("  backend-2: ").append(backend2.getTotalRequests()).append(" requests\n");
        sb.append("  backend-3: ").append(backend3.getTotalRequests()).append(" requests\n");

        // With one backend unhealthy the distribution shifts to the rest
        backend2.setHealthy(false);
        sb.append("\nAfter marking backend-2 unhealthy:\n");
        for (int i = 0; i < 4; i++) {
            var req = HttpRequest.of(HttpMethod.GET, "/api/resource");
            var resp = proxy.handleRequest(req);
            sb.append("API request -> ").append(resp.getStatus().code()).append("\n");
        }
        sb.append("  backend-1: ").append(backend1.getTotalRequests()).append(" requests\n");
        sb.append("  backend-2: ").append(backend2.getTotalRequests()).append(" requests\n");
        sb.append("  backend-3: ").append(backend3.getTotalRequests()).append(" requests\n");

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
     * Returns backend server 1.
     *
     * @return backend 1
     * @since 0.1.0
     */
    public BackendServer getBackend1() {
        return backend1;
    }

    /**
     * Returns backend server 2.
     *
     * @return backend 2
     * @since 0.1.0
     */
    public BackendServer getBackend2() {
        return backend2;
    }

    /**
     * Returns backend server 3.
     *
     * @return backend 3
     * @since 0.1.0
     */
    public BackendServer getBackend3() {
        return backend3;
    }

    @Override
    public void close() {
        proxy.close();
        host1.close();
        host2.close();
        host3.close();
    }
}
