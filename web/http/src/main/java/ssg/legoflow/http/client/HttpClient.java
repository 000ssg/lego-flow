package ssg.legoflow.http.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.transport.SocketHttpTransport;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP client built on the lego-flow {@link HttpProtocolCodec} and the
 * {@link SocketHttpTransport} wire transport.
 *
 * <p>{@link #send} performs a REAL request/response exchange over TCP:
 * the request is serialized in origin form with a {@code Host} header,
 * written to a fresh socket, and the response is read back and parsed
 * with the streaming response parser. One request per connection: every
 * request carries {@code Connection: close}, so the response is bounded
 * either by its {@code Content-Length} (complete as soon as the body is
 * fully received) or by the server closing the connection (a response
 * without a length is read to EOF). There is no connection pooling in
 * this release.</p>
 *
 * <p>Timeouts come from {@link ClientConfig#getConnectTimeout()} and
 * {@link ClientConfig#getReadTimeout()}; the read timeout is the overall
 * budget for the whole exchange (first byte, body, and the EOF wait for
 * length-less responses alike), not a per-read value.</p>
 *
 * @since 0.3.0
 */
public class HttpClient extends AbstractService<HttpResponse, HttpRequest> {

    /** Read granularity for inbound response bytes. */
    private static final int READ_CHUNK = 1 << 16;

    private final ClientConfig config;

    public HttpClient(ClientConfig config) {
        super(HttpResponse.class, HttpRequest.class,
                new ServiceDescriptor("http-client", "HTTP Client"));
        this.config = config;
    }

    public ClientConfig getConfig() { return config; }

    @SuppressWarnings("unchecked")
    @Override
    protected HttpRequest[] convertToOutput(Context ctx, HttpResponse... input) {
        return new HttpRequest[0];
    }

    @SuppressWarnings("unchecked")
    @Override
    protected HttpResponse[] convertToInput(Context ctx, HttpRequest... output) {
        return new HttpResponse[0];
    }

    /**
     * Sends a request to the given server and returns the parsed response.
     *
     * <p>Opens a fresh TCP connection, serializes the request in origin
     * form (the request URI is used verbatim as the request target),
     * ensures a {@code Host} header, and reads the response to completion
     * (Content-Length or EOF, bounded by the read timeout).</p>
     *
     * @param host the server host
     * @param port the server port
     * @param request the request to send
     * @return the parsed response
     * @throws IOException on connect failure, send failure, a stalled
     *         exchange outlasting the read budget, or a truncated response
     * @since 0.3.0
     */
    public HttpResponse send(String host, int port, HttpRequest request) throws IOException {
        var headers = request.getHeaders();
        if (headers.get(HttpHeaders.HOST) == null) {
            headers.set(HttpHeaders.HOST, host + (port == 80 ? "" : ":" + port));
        }
        var body = request.getBody();
        if (body != null && body.hasRemaining()
                && headers.get(HttpHeaders.CONTENT_LENGTH) == null) {
            // Without a length, the server's request reader truncates the
            // body at the header end (RFC 9112: a body needs a delimitation).
            headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.remaining()));
        }
        headers.set(HttpHeaders.CONNECTION, "close");

        try (var transport = SocketHttpTransport.connect(
                host, port, config.getConnectTimeout(), config.getReadTimeout())) {
            transport.send(codec().serializeRequest(request));
            return readResponse(transport);
        }
    }

    /**
     * Asynchronous variant of {@link #send} — the exchange runs on a
     * virtual thread and the future completes with the parsed response.
     *
     * @param host the server host
     * @param port the server port
     * @param request the request to send
     * @return a future for the parsed response (fails with an
     *         {@link IOException} on exchange failure)
     * @since 0.3.0
     */
    public CompletableFuture<HttpResponse> sendAsync(String host, int port, HttpRequest request) {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        return CompletableFuture
                .supplyAsync(() -> {
                    try {
                        return send(host, port, request);
                    } catch (IOException e) {
                        throw new java.util.concurrent.CompletionException(e);
                    }
                }, executor)
                .whenComplete((r, e) -> executor.shutdown());
    }

    /**
     * Reads one complete response from the transport.
     *
     * <p>Feeds inbound chunks to the streaming response parser. A
     * response with a {@code Content-Length} is complete when the parser
     * returns it. A response WITHOUT a length is read to EOF (the
     * request asked for {@code Connection: close}, so the server must
     * close after the body) and the tail bytes are appended to the body.</p>
     */
    private HttpResponse readResponse(SocketHttpTransport transport) throws IOException {
        var parser = new HttpProtocolCodec();
        var buf = ByteBuffer.allocate(READ_CHUNK);
        long deadline = System.nanoTime() + config.getReadTimeout().toNanos();

        HttpResponse response = null;
        while (true) {
            if (System.nanoTime() > deadline) {
                throw new SocketTimeoutException(
                        "No complete HTTP response within " + config.getReadTimeout());
            }
            buf.clear();
            long remainingMs = Math.max(
                    (deadline - System.nanoTime()) / 1_000_000, 1);
            int n = transport.receiveWithTimeout(buf, remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS);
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
                    appendBodyUntilEof(transport, response, deadline);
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
     * Appends raw inbound bytes to a length-less response body until the
     * server closes the connection or the overall budget expires.
     */
    private void appendBodyUntilEof(SocketHttpTransport transport, HttpResponse response,
                                    long deadline) throws IOException {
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
                        "Length-less response not closed within " + config.getReadTimeout());
            }
            buf.clear();
            long remainingMs = Math.max(
                    (deadline - System.nanoTime()) / 1_000_000, 1);
            int n = transport.receiveWithTimeout(buf, remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS);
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

    private static boolean hasContentLength(HttpResponse response) {
        String cl = response.getHeaders().get(HttpHeaders.CONTENT_LENGTH);
        return cl != null && !cl.isBlank();
    }

    private HttpProtocolCodec codec() {
        return new HttpProtocolCodec();
    }
}
