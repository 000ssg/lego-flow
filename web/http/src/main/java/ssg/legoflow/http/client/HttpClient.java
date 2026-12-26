package ssg.legoflow.http.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.http.config.ClientConfig;
import ssg.legoflow.http.core.*;
import ssg.legoflow.http.transport.SocketHttpTransport;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceDescriptor;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP client built on the lego-flow {@link HttpProtocolCodec} and the
 * {@link SocketHttpTransport} wire transport — the SOCKET branch of the
 * pair the service branch's {@code HttpClientService} shares the
 * {@link HttpExchangeCore} exchange logic with.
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
        // The branch-neutral request discipline (Host / Content-Length /
        // Connection: close) the service branch shares.
        HttpExchangeCore.prepareRequest(request, host, port);

        try (var transport = SocketHttpTransport.connect(
                host, port, config.getConnectTimeout(), config.getReadTimeout())) {
            transport.send(codec().serializeRequest(request));
            return HttpExchangeCore.readResponse(transport, config.getReadTimeout());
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

    private HttpProtocolCodec codec() {
        return new HttpProtocolCodec();
    }
}
