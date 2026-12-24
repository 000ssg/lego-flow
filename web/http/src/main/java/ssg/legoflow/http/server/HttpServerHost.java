package ssg.legoflow.http.server;

import ssg.legoflow.http.core.HttpExchangeCore;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.core.HttpRequestHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Socket-bound HTTP/1.1 server host for the {@code web/http} core.
 *
 * <p>The core's {@link HttpServer} is a transport-agnostic DP/DF service
 * (it dispatches requests but owns no socket); this host is the
 * SOCKET-BRANCH server component that puts any {@link HttpRequestHandler}
 * on a real port: it accepts connections and drives the branch-neutral
 * {@link HttpExchangeCore} exchange logic (request reading, dispatch,
 * response writing — shared with the service branch's
 * {@code HttpServerService}, the D-14 "both branches, one core" shape).
 * It is the same proven shape as the UPnP device HTTP host and the
 * http-proxy {@code ForwardProxyServer}.</p>
 *
 * <h2>Connection semantics</h2>
 * <p>One request per connection: every response carries
 * {@code Connection: close} and the socket is closed after the response
 * is written — this is what bounds a client read of a length-less
 * response (the client reads to EOF). The configured read timeout is
 * applied to each client socket, so a stalled client is bounded and
 * cannot pin a handler thread.</p>
 *
 * @since 0.3.0
 */
public final class HttpServerHost implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServerHost.class);

    /** Default per-connection read bound (the 30 s E2E scale). */
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

    private final String bindAddress;
    private final int port;
    private final HttpRequestHandler handler;
    private final Duration readTimeout;
    private final HttpProtocolCodec codec = new HttpProtocolCodec();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong requestCount = new AtomicLong(0);
    private volatile ServerSocket serverSocket;
    private volatile ExecutorService acceptExecutor;

    /**
     * Creates a server host that dispatches to the given handler.
     *
     * @param bindAddress the address to bind (e.g. "127.0.0.1")
     * @param port the port to bind (0 for an ephemeral port)
     * @param handler the request handler (router, middleware, or lambda)
     * @since 0.3.0
     */
    public HttpServerHost(String bindAddress, int port, HttpRequestHandler handler) {
        this(bindAddress, port, handler, DEFAULT_READ_TIMEOUT);
    }

    /**
     * Creates a server host with an explicit read timeout.
     *
     * @param bindAddress the address to bind
     * @param port the port to bind (0 for an ephemeral port)
     * @param handler the request handler
     * @param readTimeout the per-connection socket read bound
     * @since 0.3.0
     */
    public HttpServerHost(String bindAddress, int port, HttpRequestHandler handler,
                          Duration readTimeout) {
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        this.port = port;
        this.handler = Objects.requireNonNull(handler, "handler must not be null");
        this.readTimeout = Objects.requireNonNull(readTimeout, "readTimeout must not be null");
    }

    /**
     * Creates a server host backed by a router.
     *
     * @param bindAddress the address to bind
     * @param port the port to bind (0 for an ephemeral port)
     * @param router the router to dispatch to
     * @return the server host
     * @since 0.3.0
     */
    public static HttpServerHost of(String bindAddress, int port, HttpRouter router) {
        return new HttpServerHost(bindAddress, port, router::dispatch);
    }

    /**
     * Binds the socket and starts the accept loop.
     *
     * @throws IOException if the bind fails
     * @since 0.3.0
     */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Server host already running");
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
        LOG.info("HTTP server host listening on {}:{}", bindAddress, getPort());
        acceptExecutor = Executors.newVirtualThreadPerTaskExecutor();
        Thread.ofVirtual().name("http-server-host-accept").start(() -> {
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
     * @since 0.3.0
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
                LOG.debug("Error closing server host socket: {}", e.getMessage());
            }
        }
        var executor = acceptExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        LOG.info("HTTP server host stopped ({} requests served)", requestCount.get());
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Returns the bound port (resolves the ephemeral port after start).
     *
     * @return the port number
     * @since 0.3.0
     */
    public int getPort() {
        var socket = serverSocket;
        return socket != null ? socket.getLocalPort() : port;
    }

    /**
     * Returns the handler this host dispatches to.
     *
     * @return the request handler
     * @since 0.3.0
     */
    public HttpRequestHandler getHandler() {
        return handler;
    }

    /**
     * Returns the number of requests served since start.
     *
     * @return the request count
     * @since 0.3.0
     */
    public long getRequestCount() {
        return requestCount.get();
    }

    // --- connection handling -------------------------------------------------

    private void handleConnection(Socket clientSocket) {
        try {
            // The read timeout bounds a stalled client so it cannot pin
            // the handler thread.
            clientSocket.setSoTimeout((int) readTimeout.toMillis());
            handleExchange(clientSocket.getInputStream(), clientSocket.getOutputStream());
        } catch (IOException e) {
            LOG.debug("Connection handling error: {}", e.getMessage());
        } catch (Exception e) {
            LOG.error("Unexpected error handling server host connection: {}", e.getMessage(), e);
        } finally {
            closeQuietly(clientSocket);
        }
    }

    /**
     * The branch-neutral exchange over socket streams — the same
     * {@link HttpExchangeCore#serveExchange} logic the service branch
     * drives through a {@code ByteTransportStreamAdapter} over its
     * pipeline transport.
     */
    private void handleExchange(InputStream in, OutputStream out) throws IOException {
        var response = HttpExchangeCore.serveExchange(in, out, handler, codec);
        if (response != null) {
            requestCount.incrementAndGet();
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
