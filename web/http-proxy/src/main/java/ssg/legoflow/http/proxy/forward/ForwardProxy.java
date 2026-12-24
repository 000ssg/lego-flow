package ssg.legoflow.http.proxy.forward;

import ssg.legoflow.http.client.HttpClient;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.config.StandardProfiles;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.ProxyErrorHandler;
import ssg.legoflow.http.proxy.ProxyFilter;
import ssg.legoflow.http.proxy.ProxyHeaders;
import ssg.legoflow.http.proxy.auth.ProxyAuthenticator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP forward proxy server.
 *
 * <p>Implements both plain HTTP proxying and HTTPS tunneling via the CONNECT method.
 * For plain HTTP requests, the proxy rewrites the request URI and forwards to the
 * target server. For CONNECT requests, the proxy establishes a TCP tunnel and relays
 * bytes bidirectionally.</p>
 *
 * <p>Features:</p>
 * <ul>
 *   <li>CONNECT method (HTTPS tunneling)</li>
 *   <li>Plain HTTP request forwarding with URI rewriting</li>
 *   <li>Configurable access control</li>
 *   <li>Via header addition per RFC 7230 section 5.7.1</li>
 *   <li>X-Forwarded-For header support</li>
 *   <li>Pluggable authentication</li>
 *   <li>Request/response filtering</li>
 * </ul>
 *
 * <p>The plain-HTTP upstream leg is the lego-flow
 * {@link HttpClient} (socket branch, one request per connection) —
 * the proxy is a lego client to the origin, so the whole chain
 * (client → proxy → origin) runs on the same exchange core. TLS
 * upstreams are NOT forwarded as plain requests — they ride the
 * CONNECT tunnel, which the server path relays opaquely.</p>
 *
 * @since 0.1.0
 */
public class ForwardProxy implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ForwardProxy.class);

    private final ForwardProxyConfig config;
    private final ProxyAccessControl accessControl;
    private final ProxyErrorHandler errorHandler;
    private final List<ProxyFilter> filters = new CopyOnWriteArrayList<>();
    private final AtomicLong requestCount = new AtomicLong(0);
    private final AtomicLong tunnelCount = new AtomicLong(0);
    private ProxyAuthenticator authenticator;

    /**
     * Creates a new forward proxy with the given configuration.
     *
     * @param config the proxy configuration
     * @since 0.1.0
     */
    public ForwardProxy(ForwardProxyConfig config) {
        this(config, ProxyAccessControl.allowAll());
    }

    /**
     * Creates a new forward proxy with configuration and access control.
     *
     * @param config the proxy configuration
     * @param accessControl the access control policy
     * @since 0.1.0
     */
    public ForwardProxy(ForwardProxyConfig config, ProxyAccessControl accessControl) {
        this.config = config;
        this.accessControl = accessControl;
        this.errorHandler = new ProxyErrorHandler(config.getProxyName());
    }

    /**
     * Handles an incoming HTTP request through the proxy.
     *
     * @param request the incoming request
     * @return the response from the target or an error response
     * @since 0.1.0
     */
    public HttpResponse handleRequest(HttpRequest request) {
        requestCount.incrementAndGet();
        LOG.debug("Forward proxy handling: {} {}", request.getMethod(), request.getUri());

        // Check method allowed
        if (!config.getAllowedMethods().contains(request.getMethod())) {
            return HttpResponse.of(HttpStatus.METHOD_NOT_ALLOWED,
                    "Method " + request.getMethod() + " not allowed by proxy");
        }

        // Authenticate if required
        if (config.isAuthRequired() && authenticator != null) {
            if (!authenticator.authenticate(request)) {
                return authenticator.createChallenge();
            }
        }

        // Parse target from request
        TargetAddress target = parseTarget(request);
        if (target == null) {
            return errorHandler.badGateway("Cannot determine target host from request URI: " + request.getUri());
        }

        // Access control
        if (!accessControl.isAllowed(request, target.host(), target.port())) {
            return HttpResponse.of(HttpStatus.FORBIDDEN,
                    "Access denied: " + accessControl.getDenialReason());
        }

        // Handle CONNECT for tunneling
        if (request.getMethod() == HttpMethod.CONNECT) {
            return handleConnect(request, target);
        }

        // The upstream leg is a plain TCP lego HttpClient — an https
        // absolute-form target would need a TLS upstream this proxy
        // does not have. Say so explicitly; TLS rides the CONNECT tunnel.
        if (request.getUri().startsWith("https://")) {
            return errorHandler.badGateway(
                    "TLS upstream not supported by this proxy — use CONNECT for " + target.host());
        }

        // Handle plain HTTP proxy
        return handlePlainHttp(request, target);
    }

    /**
     * Handles a CONNECT tunnel request.
     *
     * <p><b>STUB</b> — the handler path CANNOT relay bytes (a handler
     * returns a response object), so this only records the tunnel
     * decision and answers 200. The REAL tunnel — upstream socket +
     * bidirectional byte relay — lives in the server path
     * ({@code ForwardProxyServer.handleConnect}). Never treat this
     * method as a working tunnel; tests that need the relay drive the
     * server path, not this one.</p>
     *
     * @param request the CONNECT request
     * @param target the target address
     * @return 200 Connection Established response
     * @since 0.1.0
     */
    HttpResponse handleConnect(HttpRequest request, TargetAddress target) {
        tunnelCount.incrementAndGet();
        LOG.debug("Establishing CONNECT tunnel to {}:{}", target.host(), target.port());

        // STUB decision answer — the relay is ForwardProxyServer.handleConnect
        HttpResponse response = new HttpResponse(HttpStatus.OK, HttpVersion.HTTP_1_1, new HttpHeaders());
        response.getHeaders().set(HttpHeaders.CONNECTION, "keep-alive");
        return response;
    }

    /**
     * Handles a plain HTTP proxy request by forwarding to the target.
     *
     * @param request the request to forward
     * @param target the target server address
     * @return the response from the target
     * @since 0.1.0
     */
    HttpResponse handlePlainHttp(HttpRequest request, TargetAddress target) {
        LOG.debug("Forwarding HTTP request to {}:{}{}", target.host(), target.port(), target.path());

        // Build forwarded request with rewritten URI
        HttpHeaders forwardHeaders = copyHeaders(request.getHeaders());

        // Add proxy headers
        if (config.isAddForwardedHeaders()) {
            ProxyHeaders.addForwardedFor(forwardHeaders, getClientIp(request));
        }
        if (config.isAddViaHeader()) {
            ProxyHeaders.addVia(forwardHeaders, "1.1", config.getProxyName());
        }

        // Set Host header to target
        forwardHeaders.set(HttpHeaders.HOST, target.host()
                + (target.port() != 80 && target.port() != 443 ? ":" + target.port() : ""));

        // Remove hop-by-hop headers
        removeHopByHopHeaders(forwardHeaders);

        HttpRequest forwardRequest = new HttpRequest(
                request.getMethod(), target.path(), request.getVersion(), forwardHeaders);
        if (request.getBody() != null) {
            forwardRequest.setBody(request.getBody().duplicate());
        }

        // Apply filters
        HttpRequest filteredRequest = applyRequestFilters(forwardRequest);

        // Forward to upstream via the lego HttpClient (or subclass override)
        HttpResponse upstreamResponse = performUpstreamRequest(filteredRequest, target);

        // Add Via header to response
        if (config.isAddViaHeader()) {
            ProxyHeaders.addVia(upstreamResponse.getHeaders(), "1.1", config.getProxyName());
        }

        // Apply response filters
        return applyResponseFilters(upstreamResponse);
    }

    /**
     * Forwards a request to the upstream server using the lego-flow
     * {@link HttpClient} (socket branch — a real TCP exchange, one
     * request per connection).
     *
     * <p>The request is already in origin form ({@code target.path()})
     * with the {@code Host} header set to the target; the shared
     * {@code HttpExchangeCore.prepareRequest} inside
     * {@link HttpClient#send} fills the rest (Content-Length,
     * {@code Connection: close}). Error mapping: a stalled upstream
     * (the client's read deadline) is 504 Gateway Timeout, a refused
     * connection is 502 Bad Gateway, any other I/O failure is 502.</p>
     *
     * <p>Subclasses may override this method to replace the upstream
     * communication (the unit tests override it to exercise the
     * DECISION logic only — a test that overrides this seam is NOT
     * testing the real forward path).</p>
     *
     * @param request the forwarded request with proxy headers already applied
     * @param target the resolved target address (host, port, path)
     * @return the upstream response
     * @since 0.1.0
     */
    protected HttpResponse performUpstreamRequest(HttpRequest request, TargetAddress target) {
        try {
            var clientConfig = new ClientConfig(StandardProfiles.clientMinimal());
            clientConfig.setConnectTimeout(config.getConnectionTimeout());
            clientConfig.setReadTimeout(config.getReadTimeout());
            var client = new HttpClient(clientConfig);
            return client.send(target.host(), target.port(), request);
        } catch (SocketTimeoutException e) {
            LOG.warn("Upstream timeout for {}:{}", target.host(), target.port());
            return errorHandler.gatewayTimeout("Upstream timeout: " + target.host() + ":" + target.port());
        } catch (ConnectException e) {
            LOG.warn("Cannot connect to upstream {}:{}", target.host(), target.port());
            return errorHandler.badGateway("Connection refused: " + target.host() + ":" + target.port());
        } catch (IOException e) {
            LOG.warn("I/O error forwarding to upstream {}:{}", target.host(), target.port());
            return errorHandler.badGateway("Upstream error: " + e.getMessage());
        }
    }

    /**
     * Parses the target address from the request.
     *
     * @param request the HTTP request
     * @return the target address, or null if unparseable
     * @since 0.1.0
     */
    TargetAddress parseTarget(HttpRequest request) {
        String uri = request.getUri();

        // CONNECT method: URI is host:port
        if (request.getMethod() == HttpMethod.CONNECT) {
            return parseHostPort(uri, 443);
        }

        // Absolute URI: http://host:port/path
        if (uri.startsWith("http://") || uri.startsWith("https://")) {
            try {
                URI parsed = URI.create(uri);
                String host = parsed.getHost();
                if (host == null) return null;
                int port = parsed.getPort();
                boolean ssl = uri.startsWith("https://");
                if (port < 0) port = ssl ? 443 : 80;
                String path = parsed.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                String query = parsed.getRawQuery();
                if (query != null) path = path + "?" + query;
                return new TargetAddress(host, port, path);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        // Relative URI: use Host header
        String hostHeader = request.getHeaders().get(HttpHeaders.HOST);
        if (hostHeader != null) {
            TargetAddress hostPort = parseHostPort(hostHeader, 80);
            if (hostPort != null) {
                String path = uri.isEmpty() ? "/" : uri;
                return new TargetAddress(hostPort.host(), hostPort.port(), path);
            }
        }

        return null;
    }

    private TargetAddress parseHostPort(String hostPort, int defaultPort) {
        if (hostPort == null || hostPort.isEmpty()) return null;
        int colonIdx = hostPort.lastIndexOf(':');
        if (colonIdx > 0) {
            try {
                String host = hostPort.substring(0, colonIdx);
                int port = Integer.parseInt(hostPort.substring(colonIdx + 1));
                return new TargetAddress(host, port, "/");
            } catch (NumberFormatException e) {
                return new TargetAddress(hostPort, defaultPort, "/");
            }
        }
        return new TargetAddress(hostPort, defaultPort, "/");
    }

    private HttpHeaders copyHeaders(HttpHeaders source) {
        HttpHeaders copy = new HttpHeaders();
        for (String name : source.names()) {
            for (String value : source.getAll(name)) {
                copy.add(name, value);
            }
        }
        return copy;
    }

    private void removeHopByHopHeaders(HttpHeaders headers) {
        headers.remove("proxy-authorization");
        headers.remove("proxy-connection");
        headers.remove("te");
        headers.remove("trailer");
        headers.remove("transfer-encoding");
        headers.remove("upgrade");
    }

    private String getClientIp(HttpRequest request) {
        String xff = request.getHeaders().get(ProxyHeaders.X_FORWARDED_FOR);
        if (xff != null && !xff.isEmpty()) {
            return xff.split(",")[0].trim();
        }
        return "127.0.0.1";
    }

    private HttpRequest applyRequestFilters(HttpRequest request) {
        HttpRequest result = request;
        List<ProxyFilter> sorted = new ArrayList<>(filters);
        sorted.sort(Comparator.comparingInt(ProxyFilter::getOrder));
        for (ProxyFilter filter : sorted) {
            result = filter.filterRequest(result);
        }
        return result;
    }

    private HttpResponse applyResponseFilters(HttpResponse response) {
        HttpResponse result = response;
        List<ProxyFilter> sorted = new ArrayList<>(filters);
        sorted.sort(Comparator.comparingInt(ProxyFilter::getOrder));
        for (ProxyFilter filter : sorted) {
            result = filter.filterResponse(result);
        }
        return result;
    }

    /**
     * Adds a filter to the proxy pipeline.
     *
     * @param filter the filter to add
     * @since 0.1.0
     */
    public void addFilter(ProxyFilter filter) {
        filters.add(filter);
    }

    /**
     * Removes a filter from the proxy pipeline.
     *
     * @param filter the filter to remove
     * @since 0.1.0
     */
    public void removeFilter(ProxyFilter filter) {
        filters.remove(filter);
    }

    /**
     * Sets the proxy authenticator.
     *
     * @param authenticator the authenticator
     * @since 0.1.0
     */
    public void setAuthenticator(ProxyAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    /**
     * Returns the proxy authenticator.
     *
     * @return the authenticator, or null if none is configured
     * @since 0.1.0
     */
    public ProxyAuthenticator getAuthenticator() {
        return authenticator;
    }

    /**
     * Returns the proxy configuration.
     *
     * @return the configuration
     * @since 0.1.0
     */
    public ForwardProxyConfig getConfig() {
        return config;
    }

    /**
     * Returns the access control policy.
     *
     * @return the access control
     * @since 0.1.0
     */
    public ProxyAccessControl getAccessControl() {
        return accessControl;
    }

    /**
     * Returns the total number of requests processed.
     *
     * @return the request count
     * @since 0.1.0
     */
    public long getRequestCount() {
        return requestCount.get();
    }

    /**
     * Returns the total number of CONNECT tunnels established.
     *
     * @return the tunnel count
     * @since 0.1.0
     */
    public long getTunnelCount() {
        return tunnelCount.get();
    }

    /**
     * Returns the registered filters.
     *
     * @return the filters
     * @since 0.1.0
     */
    public List<ProxyFilter> getFilters() {
        return List.copyOf(filters);
    }

    @Override
    public void close() {
        LOG.info("Forward proxy closed. Total requests: {}, tunnels: {}",
                requestCount.get(), tunnelCount.get());
    }

    /**
     * Represents a parsed target address.
     *
     * @param host the target hostname
     * @param port the target port
     * @param path the request path
     * @since 0.1.0
     */
    public record TargetAddress(String host, int port, String path) {
    }
}
