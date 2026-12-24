package ssg.legoflow.http.server;

import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpRequestHandler;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Socket-bound HTTP/1.1 server host for the {@code web/http} core.
 *
 * <p>The core's {@link HttpServer} is a transport-agnostic DP/DF service
 * (it dispatches requests but owns no socket); this host is the missing
 * server component that puts any {@link HttpRequestHandler} on a real
 * port: it accepts connections, parses requests with the lego-flow
 * {@link HttpProtocolCodec}, dispatches them to the handler (an
 * {@link HttpRouter}, an {@code AuthMiddleware}, or a plain lambda), and
 * serializes the responses. It is the same proven shape as the UPnP
 * device HTTP host and the http-proxy {@code ForwardProxyServer}.</p>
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

    /** Hard cap on the request (headers + body) the server will buffer. */
    private static final int MAX_REQUEST_BYTES = 1 << 20;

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
            var in = clientSocket.getInputStream();
            var out = clientSocket.getOutputStream();

            var requestBytes = readHttpRequest(in);
            if (requestBytes == null || requestBytes.length == 0) {
                return; // client closed the connection
            }
            HttpRequest request;
            try {
                request = codec.parseRequest(ByteBuffer.wrap(requestBytes));
            } catch (Exception e) {
                LOG.warn("Failed to parse HTTP request: {}", e.getMessage());
                writeResponse(out, HttpResponse.of(HttpStatus.BAD_REQUEST,
                        "Bad Request: " + e.getMessage()));
                return;
            }
            requestCount.incrementAndGet();

            HttpResponse response;
            try {
                response = handler.handle(new SimpleHttpContext(request), request);
                if (response == null) {
                    response = HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR,
                            "Handler returned no response");
                }
            } catch (Exception e) {
                LOG.error("Handler failed for {} {}: {}", request.getMethod(),
                        request.getUri(), e.getMessage(), e);
                response = HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error: " + e.getMessage());
            }
            writeResponse(out, response);
        } catch (IOException e) {
            LOG.debug("Connection handling error: {}", e.getMessage());
        } catch (Exception e) {
            LOG.error("Unexpected error handling server host connection: {}", e.getMessage(), e);
        } finally {
            closeQuietly(clientSocket);
        }
    }

    /**
     * Reads one HTTP request: headers plus the Content-Length body bytes.
     *
     * @param in the client input stream
     * @return the complete request bytes, or an empty array if the client
     *         closed the connection before any data
     * @throws IOException on I/O failure or if the request exceeds
     *         {@link #MAX_REQUEST_BYTES}
     * @since 0.3.0
     */
    byte[] readHttpRequest(InputStream in) throws IOException {
        var buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
            if (buffer.size() > MAX_REQUEST_BYTES) {
                throw new IOException("Request exceeds " + MAX_REQUEST_BYTES + " bytes");
            }
            byte[] all = buffer.toByteArray();
            int headerEnd = findHeaderEnd(all);
            if (headerEnd < 0) {
                continue;
            }
            int contentLength = parseContentLength(all, headerEnd);
            if (all.length >= headerEnd + 4 + contentLength) {
                return contentLength == 0
                        ? Arrays.copyOf(all, headerEnd + 4)
                        : Arrays.copyOf(all, headerEnd + 4 + contentLength);
            }
        }
        return buffer.size() == 0 ? new byte[0] : buffer.toByteArray();
    }

    /**
     * Writes the response, normalizing Content-Length and setting
     * {@code Connection: close} (one request per connection).
     */
    private void writeResponse(OutputStream out, HttpResponse response) throws IOException {
        var headers = response.getHeaders();
        headers.set(HttpHeaders.CONNECTION, "close");
        var body = response.getBody();
        int bodyLength = body == null ? 0 : body.remaining();
        if (headers.get(HttpHeaders.CONTENT_LENGTH) == null) {
            headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(bodyLength));
        }
        var serialized = codec.serializeResponse(response);
        var bytes = new byte[serialized.remaining()];
        serialized.duplicate().get(bytes);
        out.write(bytes);
        out.flush();
    }

    private static int findHeaderEnd(byte[] data) {
        byte cr = '\r';
        byte lf = '\n';
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == cr && data[i + 1] == lf && data[i + 2] == cr && data[i + 3] == lf) {
                return i;
            }
        }
        return -1;
    }

    private static int parseContentLength(byte[] data, int headerEnd) {
        String headerSection = new String(data, 0, headerEnd, StandardCharsets.UTF_8);
        for (String line : headerSection.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                try {
                    return Integer.parseInt(line.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            LOG.debug("Close error: {}", e.getMessage());
        }
    }
}
