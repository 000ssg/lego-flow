package ssg.legoflow.http.proxy.forward;

import ssg.legoflow.http.core.HttpExchangeCore;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Socket-bound host for a {@link ForwardProxy}.
 *
 * <p>The {@link ForwardProxy} is a transport-agnostic request handler; this
 * server is the missing server component that puts it on a real socket:
 * it accepts connections and drives the shared {@link HttpExchangeCore}
 * exchange steps (read, parse, write — the same core the base http
 * module's hosts run), dispatching the request to the proxy. This is the
 * same shape as the UPnP device HTTP host — an edge component that owns
 * its accept loop.</p>
 *
 * <h2>CONNECT (RFC 7231 §4.3.6)</h2>
 * <p>For CONNECT requests the server performs the proxy's guard checks
 * (authentication, target parsing, access control — the same order as
 * {@link ForwardProxy#handleRequest}), opens the upstream TCP connection,
 * answers {@code 200 Connection Established}, and relays bytes
 * bidirectionally through the {@link ConnectTunnel} until either side
 * closes. The bidirectional relay makes HTTPS tunneling real: bytes pass
 * through in both directions with the proxy unable to inspect them.</p>
 *
 * <h2>Connection semantics</h2>
 * <p>One request per connection, {@code Connection: close} on every
 * response — matches the request pattern of standard proxy clients and
 * the UPnP device host. The read timeout from the proxy configuration is
 * applied to the client AND upstream sockets, which bounds a stalled
 * tunnel in both directions (a relay read that outlives it raises
 * {@code SocketTimeoutException} and tears the tunnel down).</p>
 *
 * @since 0.1.0
 */
public final class ForwardProxyServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ForwardProxyServer.class);

    private static final byte[] CONNECT_OK =
            "HTTP/1.1 200 Connection Established\r\nConnection: keep-alive\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1);

    private final ForwardProxy proxy;
    private final String bindAddress;
    private final int port;
    private final HttpProtocolCodec codec = new HttpProtocolCodec();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong tunnelCount = new AtomicLong(0);
    private volatile ServerSocket serverSocket;
    private volatile ExecutorService acceptExecutor;

    /**
     * Creates a proxy server for the given proxy bound to the given address.
     *
     * @param proxy the forward proxy to serve
     * @param bindAddress the address to bind (e.g. "127.0.0.1")
     * @param port the port to bind (0 for an ephemeral port)
     * @since 0.1.0
     */
    public ForwardProxyServer(ForwardProxy proxy, String bindAddress, int port) {
        this.proxy = Objects.requireNonNull(proxy, "proxy must not be null");
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        this.port = port;
    }

    /**
     * Binds the socket and starts the accept loop.
     *
     * @throws IOException if the bind fails
     * @since 0.1.0
     */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Forward proxy server already running");
        }
        try {
            var socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(bindAddress, port));
            serverSocket = socket;
        } catch (IOException e) {
            running.set(false);
            throw e;
        }
        LOG.info("Forward proxy server listening on {}:{}", bindAddress, getPort());
        acceptExecutor = Executors.newVirtualThreadPerTaskExecutor();
        Thread.ofVirtual().name("forward-proxy-accept").start(() -> {
            while (running.get()) {
                try {
                    var client = serverSocket.accept();
                    acceptExecutor.submit(() -> handleConnection(client));
                } catch (IOException e) {
                    if (running.get()) {
                        LOG.debug("Accept error (server may be shutting down): {}", e.getMessage());
                    }
                }
            }
        });
    }

    /**
     * Stops the server: closes the listening socket and the accept loop.
     *
     * @since 0.1.0
     */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        var socket = serverSocket;
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException e) {
                LOG.debug("Error closing proxy server socket: {}", e.getMessage());
            }
        }
        var executor = acceptExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        LOG.info("Forward proxy server stopped (tunnels established: {})", tunnelCount.get());
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Returns the bound port (resolves the ephemeral port after start).
     *
     * @return the port number
     * @since 0.1.0
     */
    public int getPort() {
        var socket = serverSocket;
        return socket != null ? socket.getLocalPort() : port;
    }

    /**
     * Returns the proxy this server serves.
     *
     * @return the forward proxy
     * @since 0.1.0
     */
    public ForwardProxy getProxy() {
        return proxy;
    }

    /**
     * Returns the number of CONNECT tunnels established since start.
     *
     * @return the tunnel count
     * @since 0.1.0
     */
    public long getTunnelCount() {
        return tunnelCount.get();
    }

    // --- connection handling -------------------------------------------------

    private void handleConnection(Socket clientSocket) {
        String requestDesc = "?";
        try {
            // The read timeout doubles as the tunnel idle bound: a relay
            // read blocked longer than it raises SocketTimeoutException,
            // which tears the tunnel down in both directions.
            clientSocket.setSoTimeout((int) proxy.getConfig().getReadTimeout().toMillis());
            var in = clientSocket.getInputStream();
            var out = clientSocket.getOutputStream();

            // The shared per-connection exchange steps (the D-14 core the
            // base http module's hosts run) — this server only
            // special-cases CONNECT, which must relay the streams.
            var requestBytes = HttpExchangeCore.readRequest(in, HttpExchangeCore.MAX_REQUEST_BYTES);
            if (requestBytes == null || requestBytes.length == 0) {
                return; // client closed the connection
            }
            var request = HttpExchangeCore.parseRequestOrBadRequest(requestBytes, out, codec);
            if (request == null) {
                return; // 400 already written
            }
            requestDesc = request.getMethod().name() + " " + request.getUri();

            if (request.getMethod() == HttpMethod.CONNECT) {
                handleConnect(clientSocket, in, out, request);
            } else {
                HttpExchangeCore.writeResponse(out, proxy.handleRequest(request), codec);
            }
        } catch (IOException e) {
            LOG.debug("Connection handling error for {}: {}", requestDesc, e.getMessage());
        } catch (Exception e) {
            LOG.error("Unexpected error handling proxy connection for {}: {}",
                    requestDesc, e.getMessage(), e);
        } finally {
            closeQuietly(clientSocket);
        }
    }

    /**
     * Handles a CONNECT tunnel request: guard checks (in the same order as
     * {@link ForwardProxy#handleRequest}), upstream connection,
     * {@code 200 Connection Established}, then the bidirectional relay.
     */
    private void handleConnect(Socket clientSocket, InputStream in, OutputStream out,
                               HttpRequest request) throws IOException {
        var config = proxy.getConfig();

        // Guard checks — the same order as ForwardProxy.handleRequest:
        // allowed method, authentication, target parse, access control
        if (!config.getAllowedMethods().contains(HttpMethod.CONNECT)) {
            HttpExchangeCore.writeResponse(out, HttpResponse.of(HttpStatus.METHOD_NOT_ALLOWED,
                    "Method CONNECT not allowed by proxy"), codec);
            return;
        }
        var authenticator = proxy.getAuthenticator();
        if (config.isAuthRequired() && authenticator != null
                && !authenticator.authenticate(request)) {
            HttpExchangeCore.writeResponse(out, authenticator.createChallenge(), codec);
            return;
        }
        ForwardProxy.TargetAddress target = proxy.parseTarget(request);
        if (target == null) {
            HttpExchangeCore.writeResponse(out, HttpResponse.of(HttpStatus.BAD_GATEWAY,
                    "Cannot determine target host from CONNECT request URI: " + request.getUri()), codec);
            return;
        }
        if (!proxy.getAccessControl().isAllowed(request, target.host(), target.port())) {
            HttpExchangeCore.writeResponse(out, HttpResponse.of(HttpStatus.FORBIDDEN,
                    "Access denied: " + proxy.getAccessControl().getDenialReason()), codec);
            return;
        }

        Socket upstream;
        try {
            upstream = new Socket();
            upstream.setSoTimeout((int) config.getReadTimeout().toMillis());
            upstream.connect(new InetSocketAddress(target.host(), target.port()),
                    (int) config.getConnectionTimeout().toMillis());
        } catch (IOException e) {
            HttpExchangeCore.writeResponse(out, HttpResponse.of(HttpStatus.BAD_GATEWAY,
                    "Connection refused: " + target.host() + ":" + target.port()), codec);
            return;
        }

        out.write(CONNECT_OK);
        out.flush();
        tunnelCount.incrementAndGet();
        LOG.debug("CONNECT tunnel established to {}:{}", target.host(), target.port());
        try (var tunnel = new ConnectTunnel(target.host(), target.port(), in, out,
                upstream.getInputStream(), upstream.getOutputStream(),
                Duration.ofSeconds(config.getMaxTunnelIdleSeconds()))) {
            // Blocks until a relay direction closes; the socket read
            // timeouts bound a stalled direction in both directions
            tunnel.start();
        } finally {
            closeQuietly(upstream);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            LOG.debug("Close error: {}", e.getMessage());
        }
    }
}
