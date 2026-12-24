package ssg.legoflow.http.core;

import ssg.legoflow.http.server.SimpleHttpContext;
import ssg.legoflow.service.channel.ByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * Branch-neutral HTTP exchange logic — the ONE core both transport
 * branches drive (the D-14 "both branches, one core" shape the DNS
 * module uses): the socket branch feeds raw socket streams and the
 * {@code SocketHttpTransport}, the service branch feeds
 * {@code ByteTransportStreamAdapter} streams and a
 * {@code PipelineHttpTransport} over the manager's {@code DataChannel}.
 *
 * <p>Only the byte source/sink differs between the branches; the
 * request-reading, response-writing, request-preparation, response-
 * reading, and per-connection server-exchange logic below is shared.
 * Do not fork it per branch — a protocol-core fork is exactly the shape
 * the DNS D-14 decision forbids.</p>
 *
 * <h2>Connection semantics</h2>
 * <p>One request per connection: every response carries
 * {@code Connection: close}, and a response WITHOUT a Content-Length is
 * only complete when the server closes the connection (the client
 * asked for a close). The read budget bounds the WHOLE exchange —
 * first byte, body, and the EOF wait for length-less responses alike —
 * enforced as an overall deadline, never as a per-read value.</p>
 *
 * @since 0.3.0
 */
public final class HttpExchangeCore {

    private static final Logger LOG = LoggerFactory.getLogger(HttpExchangeCore.class);

    /** Hard cap on the request (headers + body) the server will buffer. */
    public static final int MAX_REQUEST_BYTES = 1 << 20;

    /** Read granularity for inbound response bytes. */
    private static final int READ_CHUNK = 1 << 16;

    private HttpExchangeCore() {
    }

    /**
     * Ensures the headers a server requires before serializing:
     * {@code Host} (omitting port 80), {@code Content-Length} when the
     * body has no delimitation (a body without a length is truncated at
     * the header end by the server-side reader), and {@code Connection:
     * close} (one request per connection).
     *
     * @param request the request to prepare (mutated in place)
     * @param host    the server host
     * @param port    the server port
     * @since 0.3.0
     */
    public static void prepareRequest(HttpRequest request, String host, int port) {
        var headers = request.getHeaders();
        if (headers.get(HttpHeaders.HOST) == null) {
            headers.set(HttpHeaders.HOST, host + (port == 80 ? "" : ":" + port));
        }
        var body = request.getBody();
        if (body != null && body.hasRemaining()
                && headers.get(HttpHeaders.CONTENT_LENGTH) == null) {
            headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.remaining()));
        }
        headers.set(HttpHeaders.CONNECTION, "close");
    }

    /**
     * Reads one HTTP request from the stream: headers plus the
     * Content-Length body bytes.
     *
     * @param in              the client input stream
     * @param maxRequestBytes the hard cap on the buffered request
     * @return the complete request bytes, or an empty array if the
     *         client closed the connection before any data
     * @throws IOException on I/O failure (incl. a read timeout while
     *         the request is incomplete) or if the request exceeds the
     *         cap
     * @since 0.3.0
     */
    public static byte[] readRequest(InputStream in, int maxRequestBytes) throws IOException {
        var buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
            if (buffer.size() > maxRequestBytes) {
                throw new IOException("Request exceeds " + maxRequestBytes + " bytes");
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
     *
     * @param out      the client output stream
     * @param response the response to write
     * @param codec    the codec that serializes it
     * @since 0.3.0
     */
    public static void writeResponse(OutputStream out, HttpResponse response,
                                     HttpProtocolCodec codec) throws IOException {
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

    /**
     * Parses the request bytes; on failure writes the 400 to the client
     * and returns {@code null}. The shared parse step the per-connection
     * loop is built from — a host that needs to special-case a request
     * BEFORE dispatching (e.g. a forward proxy that relays CONNECT)
     * reads with {@link #readRequest}, parses with this, and writes with
     * {@link #writeResponse} instead of forking the loop.
     *
     * @param requestBytes the complete request bytes (headers + body)
     * @param out          the client output stream (receives the 400 on failure)
     * @param codec        the codec that parses the request
     * @return the parsed request, or {@code null} when parsing failed
     *         (a 400 was written in that case — the request was never
     *         understood, so the caller's counter counts parsed requests
     *         only)
     * @throws IOException if writing the 400 fails
     * @since 0.3.0
     */
    public static HttpRequest parseRequestOrBadRequest(byte[] requestBytes, OutputStream out,
                                                       HttpProtocolCodec codec) throws IOException {
        try {
            return codec.parseRequest(ByteBuffer.wrap(requestBytes));
        } catch (Exception e) {
            LOG.warn("Failed to parse HTTP request: {}", e.getMessage());
            writeResponse(out, HttpResponse.of(HttpStatus.BAD_REQUEST,
                    "Bad Request: " + e.getMessage()), codec);
            return null;
        }
    }

    /**
     * Serves one complete connection: read the request, parse it,
     * dispatch it to the handler, and write the response. The per-
     * connection loop both branches run — the socket branch over socket
     * streams ({@code HttpServerHost}), the service branch over
     * {@code ByteTransportStreamAdapter} streams
     * ({@code HttpServerService}/{@code HttpServerChannelHandler}).
     *
     * @param in       the client input stream
     * @param out      the client output stream
     * @param handler  the request handler to dispatch to
     * @param codec    the codec that parses the request and serializes the response
     * @return the response that was written, or {@code null} when the
     *         client closed the connection before sending a request or
     *         the request did not parse (a 400 is written in that case,
     *         but the request was never understood — the caller's
     *         request counter counts successfully parsed requests only)
     * @throws IOException on I/O failure
     * @since 0.3.0
     */
    public static HttpResponse serveExchange(InputStream in, OutputStream out,
                                             HttpRequestHandler handler, HttpProtocolCodec codec)
            throws IOException {
        var requestBytes = readRequest(in, MAX_REQUEST_BYTES);
        if (requestBytes == null || requestBytes.length == 0) {
            return null; // client closed the connection
        }
        var request = parseRequestOrBadRequest(requestBytes, out, codec);
        if (request == null) {
            return null;
        }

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
        writeResponse(out, response, codec);
        return response;
    }

    /**
     * Reads one complete response from the transport.
     *
     * <p>Feeds inbound chunks to the streaming response parser. A
     * response with a {@code Content-Length} is complete when the
     * parser returns it. A response WITHOUT a length is read to EOF
     * (the request asked for {@code Connection: close}, so the server
     * must close after the body) and the tail bytes are appended to the
     * body. The read budget is the overall deadline for the whole read.</p>
     *
     * @param transport   the transport to read from (any branch)
     * @param readBudget  the overall budget for the whole response read
     * @return the parsed response
     * @throws IOException on EOF before a complete response
     * @throws SocketTimeoutException if the budget expires first
     * @since 0.3.0
     */
    public static HttpResponse readResponse(ByteTransport transport, Duration readBudget)
            throws IOException {
        var parser = new HttpProtocolCodec();
        var buf = ByteBuffer.allocate(READ_CHUNK);
        long deadline = System.nanoTime() + readBudget.toNanos();

        HttpResponse response = null;
        while (true) {
            if (System.nanoTime() > deadline) {
                throw new SocketTimeoutException(
                        "No complete HTTP response within " + readBudget);
            }
            buf.clear();
            long remainingMs = Math.max(
                    (deadline - System.nanoTime()) / 1_000_000, 1);
            int n = transport.receiveWithTimeout(buf, remainingMs, TimeUnit.MILLISECONDS);
            if (n > 0) {
                buf.flip();
                var parsed = parser.parseResponseStreaming(buf);
                if (parsed != null && response == null) {
                    response = parsed;
                    if (hasContentLength(response)) {
                        return response; // complete by construction
                    }
                    // Length-less: the parser cannot be fed the tail (it
                    // would treat it as a new message) — append raw.
                    appendBodyUntilEof(transport, response, deadline, readBudget);
                    return response;
                }
            } else if (transport.hasReachedEof()) {
                if (response != null) {
                    return response; // length-less body ended at EOF
                }
                throw new IOException("Connection closed before a complete HTTP response");
            } else {
                // Timed out while open — loop against the overall deadline.
            }
        }
    }

    /**
     * Returns whether the response carries a Content-Length.
     *
     * @param response the response to inspect
     * @return true when a non-blank Content-Length header is present
     * @since 0.3.0
     */
    public static boolean hasContentLength(HttpResponse response) {
        String cl = response.getHeaders().get(HttpHeaders.CONTENT_LENGTH);
        return cl != null && !cl.isBlank();
    }

    /**
     * Appends raw inbound bytes to a length-less response body until the
     * server closes the connection or the overall budget expires.
     */
    private static void appendBodyUntilEof(ByteTransport transport, HttpResponse response,
                                           long deadline, Duration readBudget) throws IOException {
        var tail = new ByteArrayOutputStream();
        var existing = response.getBody();
        if (existing != null && existing.hasRemaining()) {
            var dup = existing.duplicate();
            var bytes = new byte[dup.remaining()];
            dup.get(bytes);
            tail.writeBytes(bytes);
        }
        var buf = ByteBuffer.allocate(READ_CHUNK);
        while (!transport.hasReachedEof()) {
            if (System.nanoTime() > deadline) {
                throw new SocketTimeoutException(
                        "Length-less response not closed within " + readBudget);
            }
            buf.clear();
            long remainingMs = Math.max(
                    (deadline - System.nanoTime()) / 1_000_000, 1);
            int n = transport.receiveWithTimeout(buf, remainingMs, TimeUnit.MILLISECONDS);
            if (n > 0) {
                buf.flip();
                var bytes = new byte[buf.remaining()];
                buf.get(bytes);
                tail.writeBytes(bytes);
            } else if (transport.isOpen() && !transport.hasReachedEof()) {
                // per-read quiet — loop against the overall deadline
            } else {
                break;
            }
        }
        response.setBody(ByteBuffer.wrap(tail.toByteArray()));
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
        String headerSection = new String(data, 0, headerEnd, java.nio.charset.StandardCharsets.UTF_8);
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
}
