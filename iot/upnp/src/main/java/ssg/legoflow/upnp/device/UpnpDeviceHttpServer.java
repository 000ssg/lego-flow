package ssg.legoflow.upnp.device;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.blocks.DefaultContext;
import ssg.legoflow.http.config.ServerConfig;
import ssg.legoflow.http.core.HttpMethod;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.feature.HttpFeatureSet;
import ssg.legoflow.http.server.HttpServer;
import ssg.legoflow.upnp.gena.GenaEventServer;
import ssg.legoflow.upnp.soap.SoapConstants;
import ssg.legoflow.upnp.soap.SoapFault;
import ssg.legoflow.upnp.soap.SoapMessage;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * The device-side HTTP host for UPnP devices.
 *
 * <p>UPnP devices serve four kinds of traffic on one HTTP port (UDA section
 * 1.4): the device description XML, the SCPD documents, the SOAP control
 * endpoints (POST), the content bytes (GET), and the GENA event endpoints
 * (SUBSCRIBE/UNSUBSCRIBE). This host provides all of them.
 *
 * <p>Standard HTTP traffic is parsed with the lego-flow
 * {@link HttpProtocolCodec} and dispatched through a lego-flow
 * {@link HttpServer} router; GENA methods are non-standard HTTP verbs
 * (SUBSCRIBE/UNSUBSCRIBE are not in the {@link HttpMethod} enum), so they
 * are parsed and dispatched here and handed to the per-endpoint
 * {@link GenaEventServer}.
 *
 * <p>Connections are accepted on a virtual thread; each connection is
 * handled on its own virtual thread with one request per connection
 * (Connection: close), which matches the request pattern of UPnP control
 * point clients.
 *
 * @since 0.1.0
 */
public final class UpnpDeviceHttpServer implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(UpnpDeviceHttpServer.class);
    private static final int MAX_REQUEST_SIZE = 1024 * 1024; // 1MB max request size
    private static final int CONNECTION_READ_TIMEOUT_MS = 30_000;

    /**
     * Dispatches a SOAP action on one control endpoint.
     *
     * @since 0.1.0
     */
    @FunctionalInterface
    public interface SoapDispatcher {
        /**
         * Invokes a service action.
         *
         * @param actionName the action name from the SOAP envelope
         * @param args       the input arguments
         * @return the output arguments
         * @throws IllegalArgumentException for an unknown action
         * @since 0.1.0
         */
        Map<String, String> invoke(String actionName, Map<String, String> args);
    }

    private record StaticResource(String contentType, byte[] content) {
    }

    private final String bindAddress;
    private final int port;
    private final String advertisedHost;
    private final HttpProtocolCodec codec = new HttpProtocolCodec();
    private final DefaultContext context = new DefaultContext();
    private final HttpServer router = new HttpServer(
            "upnp-device-" + Math.abs(System.identityHashCode(this)),
            new ServerConfig(new HttpFeatureSet("upnp-device")));
    private final Map<String, StaticResource> resources = new ConcurrentHashMap<>();
    private final Map<String, SoapDispatcher> controlEndpoints = new ConcurrentHashMap<>();
    private final Map<String, GenaEventServer> eventEndpoints = new ConcurrentHashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ServerSocket serverSocket;
    private volatile ExecutorService acceptExecutor;

    /**
     * Creates a new device HTTP host bound to the given address and port.
     *
     * @param bindAddress the address to bind (e.g. "0.0.0.0" or "127.0.0.1")
     * @param port        the port to bind (0 for an ephemeral port)
     * @param advertisedHost the host address used in the base URL that
     *                      discovery clients should use to reach this host
     * @since 0.1.0
     */
    public UpnpDeviceHttpServer(String bindAddress, int port, String advertisedHost) {
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        this.port = port;
        this.advertisedHost = Objects.requireNonNull(advertisedHost, "advertisedHost must not be null");
        router.setCompressionEnabled(false);
        // Resources are registered dynamically (content items arrive at
        // runtime), so dispatch is the router's default handler.
        router.getRouter().setDefaultHandler((ctx, request) ->
                dispatch(pathOnly(request.getUri()), request));
    }

    /**
     * Registers a static GET resource (description XML, SCPD document, content bytes).
     *
     * @param path        the request path (e.g. "/description.xml")
     * @param contentType the Content-Type header value
     * @param content     the response body
     * @since 0.1.0
     */
    public void addResource(String path, String contentType, byte[] content) {
        resources.put(normalize(path),
                new StaticResource(contentType, Objects.requireNonNull(content, "content")));
    }

    /**
     * Removes a previously registered static GET resource.
     *
     * @param path the request path
     * @since 0.1.0
     */
    public void removeResource(String path) {
        resources.remove(normalize(path));
    }

    /**
     * Registers a SOAP control endpoint: POST requests on the path are
     * parsed as SOAP envelopes and dispatched to the given dispatcher.
     *
     * @param path       the control URL path (e.g. "/contentDirectory/control")
     * @param dispatcher the action dispatcher
     * @since 0.1.0
     */
    public void addControlEndpoint(String path, SoapDispatcher dispatcher) {
        controlEndpoints.put(normalize(path),
                Objects.requireNonNull(dispatcher, "dispatcher must not be null"));
    }

    /**
     * Registers a GENA event endpoint: SUBSCRIBE/UNSUBSCRIBE requests on the
     * path are handled by the given GENA server, which owns the outbound
     * NOTIFY delivery.
     *
     * @param path the event subscription URL path (e.g. "/contentDirectory/event")
     * @param gena the GENA event server for this endpoint
     * @since 0.1.0
     */
    public void addEventEndpoint(String path, GenaEventServer gena) {
        eventEndpoints.put(normalize(path),
                Objects.requireNonNull(gena, "gena must not be null"));
    }

    /**
     * Binds the socket and starts the accept loop.
     *
     * @throws IOException if the bind fails
     * @since 0.1.0
     */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Device HTTP host already running");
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
        LOG.info("UPnP device HTTP host listening on {}:{} (advertised as {})",
                bindAddress, getPort(), getBaseUrl());
        acceptExecutor = Executors.newVirtualThreadPerTaskExecutor();
        Thread.ofVirtual().name("upnp-device-http-accept").start(() -> {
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
     * Stops the host: closes the listening socket and the accept loop.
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
                LOG.debug("Error closing device host socket: {}", e.getMessage());
            }
        }
        var executor = acceptExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        LOG.info("UPnP device HTTP host stopped");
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
     * Returns the base URL that discovery clients use to reach this host.
     *
     * @return the base URL string
     * @since 0.1.0
     */
    public String getBaseUrl() {
        return "http://" + advertisedHost + ":" + getPort();
    }

    // --- connection handling -------------------------------------------------

    private void handleConnection(java.net.Socket clientSocket) {
        String requestDesc = "?";
        try {
            clientSocket.setSoTimeout(CONNECTION_READ_TIMEOUT_MS);
            var in = clientSocket.getInputStream();
            var out = clientSocket.getOutputStream();

            var requestBytes = readHttpRequest(in);
            if (requestBytes == null || requestBytes.length == 0) {
                return; // client closed the connection
            }

            var headerEnd = findHeaderEnd(requestBytes);
            if (headerEnd < 0) {
                writeRawResponse(out, HttpStatus.BAD_REQUEST, "Bad Request", Map.of(), null);
                return;
            }
            var headerSection = new String(requestBytes, 0, headerEnd, StandardCharsets.UTF_8);
            var lines = headerSection.split("\r\n");
            var requestLine = lines[0].split(" ", 3);
            if (requestLine.length < 3) {
                writeRawResponse(out, HttpStatus.BAD_REQUEST, "Bad Request", Map.of(), null);
                return;
            }
            var method = requestLine[0];
            var path = pathOnly(requestLine[1]);
            requestDesc = method + " " + path;

            // GENA verbs are outside the HttpMethod enum — raw dispatch here
            if ("SUBSCRIBE".equals(method) || "UNSUBSCRIBE".equals(method)) {
                var gena = eventEndpoints.get(path);
                if (gena == null) {
                    writeRawResponse(out, HttpStatus.NOT_FOUND, "Not Found", Map.of(), null);
                    return;
                }
                var result = gena.handle(method, parseHeaders(lines));
                writeRawResponse(out, statusFromCode(result.status()), reason(result.status()),
                        result.headers(), null);
                return;
            }

            // Standard HTTP through the lego codec + router
            HttpRequest request;
            try {
                request = codec.parseRequest(ByteBuffer.wrap(requestBytes));
            } catch (Exception e) {
                LOG.warn("Failed to parse HTTP request: {}", e.getMessage());
                writeRawResponse(out, HttpStatus.BAD_REQUEST, "Bad Request", Map.of(), null);
                return;
            }

            HttpResponse response;
            try {
                response = router.handleRequest(context, request);
            } catch (Exception e) {
                LOG.error("Request handler error for {} {}: {}", method, path, e.getMessage(), e);
                response = HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error: " + e.getMessage());
            }
            writeLegoResponse(out, response);
        } catch (IOException e) {
            LOG.debug("Connection handling error for {}: {}", requestDesc, e.getMessage());
        } catch (Exception e) {
            LOG.error("Unexpected error handling device connection for {}",
                    requestDesc, e);
        } finally {
            closeQuietly(clientSocket);
        }
    }

    private HttpResponse dispatch(String path, HttpRequest request) {
        var method = request.getMethod();
        if (method == HttpMethod.GET || method == HttpMethod.HEAD) {
            var resource = resources.get(path);
            if (resource != null) {
                var response = HttpResponse.of(HttpStatus.OK);
                response.getHeaders().set("Content-Type", resource.contentType());
                response.setBody(ByteBuffer.wrap(resource.content().clone()));
                return response;
            }
        }
        if (method == HttpMethod.POST) {
            var dispatcher = controlEndpoints.get(path);
            if (dispatcher != null) {
                return handleSoap(dispatcher, request);
            }
        }
        return HttpResponse.of(HttpStatus.NOT_FOUND, "Not Found: " + path);
    }

    /**
     * Parses the SOAP request body, dispatches the action, and maps the
     * outcome to the UPnP SOAP response or fault (UDA section 9.5.8.2):
     * unknown action → 401, bad argument value → 402, other action failure
     * → 501, unknown service / unimplemented → 602. Faults are answered
     * with HTTP 500, as real UPnP devices do.
     */
    private HttpResponse handleSoap(SoapDispatcher dispatcher, HttpRequest request) {
        var body = request.getBody() != null
                ? request.getBodyAsString(StandardCharsets.UTF_8) : "";
        SoapMessage message;
        try {
            message = SoapMessage.parseRequest(body);
        } catch (IllegalArgumentException e) {
            LOG.debug("SOAP request parse failed: {}", e.getMessage());
            return soapResponse(HttpStatus.BAD_REQUEST,
                    SoapMessage.serializeFault(new SoapFault(
                            SoapConstants.ERROR_INVALID_ARGS,
                            "Invalid Args: " + e.getMessage())));
        }
        try {
            var output = dispatcher.invoke(message.actionName(), message.arguments());
            var response = SoapMessage.response(
                    message.serviceType(), message.actionName(), output);
            return soapResponse(HttpStatus.OK, response.serializeResponse());
        } catch (NumberFormatException | IllegalStateException e) {
            // Invalid argument value (NumberFormatException is an
            // IllegalArgumentException — it must be caught first)
            return soapResponse(HttpStatus.INTERNAL_SERVER_ERROR,
                    SoapMessage.serializeFault(new SoapFault(
                            SoapConstants.ERROR_INVALID_ARGS,
                            "Invalid Args: " + e.getMessage())));
        } catch (IllegalArgumentException e) {
            var code = e.getMessage() != null && e.getMessage().startsWith("Unknown action")
                    ? SoapConstants.ERROR_INVALID_ACTION
                    : SoapConstants.ERROR_OPTIONAL_ACTION_NOT_IMPLEMENTED;
            return soapResponse(HttpStatus.INTERNAL_SERVER_ERROR,
                    SoapMessage.serializeFault(new SoapFault(code, e.getMessage())));
        }
    }

    private static HttpResponse soapResponse(HttpStatus status, String xml) {
        var response = HttpResponse.of(status, xml);
        response.getHeaders().set("Content-Type", SoapConstants.CONTENT_TYPE);
        return response;
    }

    private void writeLegoResponse(OutputStream out, HttpResponse response) throws IOException {
        response.getHeaders().set("Connection", "close");
        var body = response.getBody();
        var bodyBytes = body != null && body.hasArray()
                ? Arrays.copyOfRange(body.array(), body.arrayOffset(),
                        body.arrayOffset() + body.remaining())
                : readBody(body);
        var sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(response.getStatus().code()).append(' ')
                .append(response.getStatus().reason()).append("\r\n");
        var written = new java.util.HashSet<String>();
        for (var name : response.getHeaders().names()) {
            if (!written.add(name.toLowerCase(Locale.ROOT))) {
                continue; // the codec would write the header twice
            }
            if (name.equalsIgnoreCase("Content-Length")
                    || name.equalsIgnoreCase("Content-Type")) {
                continue; // set below from the actual body
            }
            sb.append(name).append(": ").append(response.getHeaders().get(name)).append("\r\n");
        }
        sb.append("Content-Type: ").append(
                response.getHeaders().get("Content-Type") != null
                        ? response.getHeaders().get("Content-Type") : "text/plain").append("\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(bodyBytes);
        out.flush();
    }

    private static byte[] readBody(ByteBuffer body) {
        if (body == null) {
            return new byte[0];
        }
        var bytes = new byte[body.remaining()];
        body.duplicate().get(bytes);
        return bytes;
    }

    /**
     * Writes a raw HTTP response (status line, headers, optional body).
     * Used for GENA responses and pre-codec parse errors.
     */
    private static void writeRawResponse(OutputStream out, HttpStatus status, String reason,
                                         Map<String, String> headers, byte[] body)
            throws IOException {
        var sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status.code()).append(' ').append(reason).append("\r\n");
        for (var entry : headers.entrySet()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        sb.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null) {
            out.write(body);
        }
        out.flush();
    }

    private static HttpStatus statusFromCode(int code) {
        for (var status : HttpStatus.values()) {
            if (status.code() == code) {
                return status;
            }
        }
        return code >= 200 && code < 300 ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private static String reason(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 412 -> "Precondition Failed";
            default -> "Error";
        };
    }

    /**
     * Reads one HTTP request: headers until CRLFCRLF, then the body per
     * Content-Length.
     */
    private byte[] readHttpRequest(InputStream in) throws IOException {
        var acc = new ByteArrayOutputStream(8192);
        var buf = new byte[4096];
        int headerEnd = -1;
        while (headerEnd < 0) {
            var n = in.read(buf);
            if (n < 0) {
                return acc.size() == 0 ? null : acc.toByteArray();
            }
            acc.write(buf, 0, n);
            if (acc.size() > MAX_REQUEST_SIZE) {
                LOG.warn("Request exceeds maximum size of {} bytes", MAX_REQUEST_SIZE);
                return null;
            }
            headerEnd = findHeaderEnd(acc.toByteArray());
        }
        // The read chunks that delivered the headers may already carry part
        // (or all) of the body — read only the remainder from the stream,
        // or the connection stalls waiting for bytes the client never sends.
        var contentLength = parseContentLength(
                new String(acc.toByteArray(), 0, headerEnd, StandardCharsets.UTF_8));
        var bufferedBody = acc.size() - headerEnd - 4;
        var remaining = contentLength - bufferedBody;
        if (remaining > 0) {
            var body = in.readNBytes(remaining);
            if (body.length < remaining) {
                throw new IOException("Short read: expected " + contentLength
                        + " body bytes, got " + (bufferedBody + body.length));
            }
            acc.write(body);
        } else if (remaining < 0) {
            throw new IOException("Request body exceeds Content-Length by " + -remaining
                    + " bytes");
        }
        return acc.toByteArray();
    }

    private static int findHeaderEnd(byte[] bytes) {
        for (int i = 0; i <= bytes.length - 4; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n'
                    && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static int parseContentLength(String headerSection) {
        for (var line : headerSection.split("\r\n")) {
            var lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("content-length:")) {
                try {
                    return Integer.parseInt(line.substring("content-length:".length()).trim());
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    /** Case-preserving header map (GENA lookups are case-insensitive). */
    private static Map<String, String> parseHeaders(String[] lines) {
        var headers = new LinkedHashMap<String, String>();
        for (int i = 1; i < lines.length; i++) {
            var idx = lines[i].indexOf(':');
            if (idx > 0) {
                headers.put(lines[i].substring(0, idx).trim(),
                        lines[i].substring(idx + 1).trim());
            }
        }
        return headers;
    }

    private static String pathOnly(String uri) {
        var idx = uri.indexOf('?');
        return idx >= 0 ? uri.substring(0, idx) : uri;
    }

    private static String normalize(String path) {
        return path.startsWith("/") ? path : "/" + path;
    }

    private static void closeQuietly(java.net.Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best-effort close
            }
        }
    }
}
