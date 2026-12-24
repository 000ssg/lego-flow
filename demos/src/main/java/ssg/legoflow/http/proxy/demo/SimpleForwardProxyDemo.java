package ssg.legoflow.http.proxy.demo;

import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.forward.ForwardProxyServer;
import ssg.legoflow.http.proxy.forward.ProxyAccessControl;
import ssg.legoflow.http.server.HttpServerHost;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Basic forward proxy demo — the REAL loopback chain:
 *
 * <pre>
 *   lego HttpClient ──absolute-form──▶ ForwardProxyServer ──lego HttpClient──▶ lego HttpServerHost (origin)
 * </pre>
 *
 * <p>Every hop is a lego-flow component over a real socket: the client
 * speaks the forward-proxy contract (absolute-URI request line,
 * RFC 7230 §5.1.2), the proxy server drives the shared
 * {@code HttpExchangeCore} and dispatches to the {@link ForwardProxy},
 * whose upstream leg is itself the lego {@code HttpClient}. No canned
 * responses, no seam overrides.</p>
 *
 * <p>CONNECT (the HTTPS tunnel) is deliberately absent from this demo:
 * the lego client cannot drive the raw byte relay, and the handler-path
 * CONNECT is an explicit STUB — the real bidirectional tunnel is
 * verified by {@code ForwardProxyServerTest} (loopback) and the
 * {@code interop-web} group.</p>
 *
 * @since 0.1.0
 */
public class SimpleForwardProxyDemo implements AutoCloseable {

    private final HttpServerHost origin;
    private final ForwardProxy proxy;
    private final ForwardProxyServer proxyServer;
    private final HttpClient client;

    /**
     * Builds the chain: a lego origin server, the forward proxy on its
     * own socket, and the lego client that drives the chain.
     *
     * @throws IOException if a server bind fails
     * @since 0.1.0
     */
    public SimpleForwardProxyDemo() throws IOException {
        // Origin — a real lego HTTP server on an ephemeral port
        origin = new HttpServerHost("127.0.0.1", 0, (ctx, request) -> {
            if (request.getMethod() == HttpMethod.POST) {
                var body = request.getBody();
                var bytes = new byte[body.remaining()];
                body.duplicate().get(bytes);
                return HttpResponse.of(HttpStatus.OK,
                        new String(bytes, StandardCharsets.UTF_8));
            }
            return HttpResponse.of(HttpStatus.OK, "origin-response " + request.getUri());
        });
        origin.start();

        // Proxy — the real handler (lego HttpClient upstream, no overrides)
        var config = new ForwardProxyConfig();
        config.setProxyName("demo-forward-proxy");
        var accessControl = ProxyAccessControl.allowHosts(
                Set.of("127.0.0.1", "example.com", "api.example.com", "localhost"));
        proxy = new ForwardProxy(config, accessControl);
        proxyServer = new ForwardProxyServer(proxy, "127.0.0.1", 0);
        proxyServer.start();

        // Client — the lego client speaking the forward-proxy contract
        client = new HttpClient(new ClientConfig(StandardProfiles.clientMinimal()));
    }

    /**
     * Runs the demo: GET and POST through the real chain, plus a blocked
     * host rejected by access control before it ever reaches the origin.
     *
     * @return the results summary
     * @throws IOException if an exchange fails
     * @since 0.1.0
     */
    public String run() throws IOException {
        var sb = new StringBuilder();
        var proxyPort = proxyServer.getPort();
        var originPort = origin.getPort();

        // 1. GET through the real chain
        var get = HttpRequest.of(HttpMethod.GET, "http://127.0.0.1:" + originPort + "/page");
        get.getHeaders().set(HttpHeaders.HOST, "127.0.0.1:" + originPort);
        var getResp = client.send("127.0.0.1", proxyPort, get);
        sb.append("GET /page -> ").append(getResp.getStatus().code())
                .append(" body=").append(getResp.getBodyAsString()).append("\n");

        // 2. POST body through the chain
        var post = HttpRequest.of(HttpMethod.POST, "http://127.0.0.1:" + originPort + "/echo");
        post.getHeaders().set(HttpHeaders.HOST, "127.0.0.1:" + originPort);
        post.setBody(ByteBuffer.wrap("echo-me".getBytes(StandardCharsets.UTF_8)));
        var postResp = client.send("127.0.0.1", proxyPort, post);
        sb.append("POST /echo -> ").append(postResp.getStatus().code())
                .append(" body=").append(postResp.getBodyAsString()).append("\n");

        // 3. Blocked host — 403 from access control, never reaches the origin
        var blocked = HttpRequest.of(HttpMethod.GET, "http://blocked.com/secret");
        blocked.getHeaders().set(HttpHeaders.HOST, "blocked.com");
        var blockedResp = client.send("127.0.0.1", proxyPort, blocked);
        sb.append("GET blocked.com -> ").append(blockedResp.getStatus().code()).append("\n");

        sb.append("Total requests: ").append(proxy.getRequestCount()).append("\n");
        return sb.toString();
    }

    /**
     * Returns the forward proxy instance.
     *
     * @return the proxy
     * @since 0.1.0
     */
    public ForwardProxy getProxy() {
        return proxy;
    }

    /**
     * Returns the proxy server's bound port.
     *
     * @return the port
     * @since 0.1.0
     */
    public int getProxyPort() {
        return proxyServer.getPort();
    }

    /**
     * Returns the origin server's bound port.
     *
     * @return the port
     * @since 0.1.0
     */
    public int getOriginPort() {
        return origin.getPort();
    }

    /**
     * Sends a request through the proxy chain to the given absolute URI.
     *
     * @param absoluteUri the origin URI (absolute form)
     * @return the response
     * @throws IOException if the exchange fails
     * @since 0.1.0
     */
    public HttpResponse sendToOrigin(String absoluteUri) throws IOException {
        var request = HttpRequest.of(HttpMethod.GET, absoluteUri);
        request.getHeaders().set(HttpHeaders.HOST, java.net.URI.create(absoluteUri).getAuthority());
        return client.send("127.0.0.1", proxyServer.getPort(), request);
    }

    @Override
    public void close() {
        proxyServer.close();
        proxy.close();
        origin.close();
    }
}
