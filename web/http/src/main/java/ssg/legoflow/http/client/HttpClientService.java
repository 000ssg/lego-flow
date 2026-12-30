package ssg.legoflow.http.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpExchangeCore;
import ssg.legoflow.http.core.HttpProtocolCodec;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.transport.PipelineHttpTransport;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service-based HTTP client (DP/DF/service branch).
 *
 * <p>The protocol core is the shared {@link HttpExchangeCore} — the
 * request preparation and the response read are the same code the
 * socket branch's {@code HttpClient} runs, only the byte source/sink
 * differs (the D-14 "both branches, one core" shape): here each
 * exchange is a per-exchange {@link PipelineHttpTransport} connection
 * — a non-blocking {@link SocketChannel} registered with the service
 * channel manager and driven by its selector, exposed to the core
 * through the transport itself.
 *
 * <p><b>Connection semantics</b> (shared with the socket branch): one
 * request per connection — every request carries
 * {@code Connection: close}, and the socket branch's {@code send} opens
 * a fresh connection per request; the service branch mirrors that
 * exactly (a fresh per-exchange connection, the DNS one-shot TCP
 * fallback shape, which the manager's load-tolerance history proved
 * under the 3000-exchange loop). There is no connection pooling in
 * this release.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var client = HttpClientService.builder("127.0.0.1", 8080)
 *     .name("http-client")
 *     .build();
 * client.connect(ctx);
 * HttpResponse response = client.send(
 *         ssg.legoflow.http.core.HttpRequest.of(
 *                 ssg.legoflow.http.core.HttpMethod.GET, "/"));
 * }</pre>
 *
 * @since 0.3.0
 */
public final class HttpClientService extends AbstractService<HttpResponse, HttpRequest> {

    private static final Logger LOG = LoggerFactory.getLogger(HttpClientService.class);

    /** Default connect budget (the D-38 30 s policy scale): the async
     *  connect's onConnect dispatch rides the selector loop, and under
     *  the documented 5–15 s dispatch regime (whole-JVM stalls up to
     *  3 min) a shorter budget reads a healthy connect as failed — the
     *  same constant the DNS TCP-fallback latch carries. A refused
     *  loopback port still fails fast: the manager's EOF path fires
     *  onDisconnect, which releases the latch immediately with the
     *  cause, without riding the full budget. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 30_000;

    /** Default per-exchange read budget (parity with the socket branch's
     *  {@code ClientConfig} 30 s default — the overall budget for the
     *  whole response read, first byte, body, and the EOF wait for
     *  length-less responses alike). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 30_000;

    /** Initial inbound ring of the per-exchange transport (the default
     *  is 64 KB). Inbound is the response — small in the common case,
     *  the ring grows on demand for a large body, so the 8 KB start
     *  only removes the 64 KB pre-allocation multiplied by the number
     *  of short-lived exchanges (the DNS one-shot OOM shape, run
     *  136373492986). */
    private static final int RING_INITIAL = 8192;

    private final String host;
    private final int port;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile InetSocketAddress server;
    private final AtomicInteger exchangeIds = new AtomicInteger(0);

    HttpClientService(Builder builder) {
        super(HttpResponse.class, HttpRequest.class,
                new ServiceDescriptor(builder.name, "HTTP Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        // One request per connection (no pooling): there is no persistent
        // channel to establish — each send() opens its own per-exchange
        // connection (the socket branch's send shape, the DNS one-shot
        // precedent). connect() validates the rig and resolves the target.
        if (ctx.getChannelManager() == null) {
            throw new IllegalStateException(
                    "ChannelManager not configured — the service branch needs a channel manager"
                            + " (context attribute \"channelManager\")");
        }
        this.server = new InetSocketAddress(host, port);
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        transitionTo(ProcessorState.STOPPED);
    }

    /**
     * Sends a request and returns the parsed response — one request per
     * connection: a fresh per-exchange connection is opened, the request
     * is written through the transport's outbound queue (the selector
     * drains it), and the response is read back through the branch-
     * neutral {@link HttpExchangeCore#readResponse} (the overall budget
     * is the whole read — first byte, body, and the EOF wait for
     * length-less responses alike).
     *
     * <p>Unlike the socket branch this method is NOT idempotent-retryable:
     * a request (e.g. POST) may have been delivered, so an exchange that
     * fails before a full response is surfaced, not retried.
     *
     * @param request the request to send (its URI is used verbatim as the
     *                request target, origin form)
     * @return the parsed response
     * @throws IOException on connect failure, send failure, a stalled
     *                     exchange outlasting the read budget, or a
     *                     truncated response
     * @since 0.3.0
     */
    public HttpResponse send(HttpRequest request) throws IOException {
        Objects.requireNonNull(request, "request must not be null");
        if (!isConnected()) {
            throw new IllegalStateException("connect() has not been called");
        }
        var mgr = getServiceContext().getChannelManager();
        if (mgr == null) {
            throw new IllegalStateException(
                    "ChannelManager not configured — connect() with a channel-manager context first");
        }

        // A fresh per-exchange connection: its own identity in the channel
        // manager (the DNS one-shot fallback shape — the manager keys
        // channels by service name, and same-named concurrent services
        // cross-wire their event pipelines).
        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        var dataChannel = new TcpDataChannel(socketChannel);
        var pipeline = new PipelineHttpTransport(dataChannel, RING_INITIAL);
        var svc = new ExchangeService(
                "http-" + getDescriptor().name() + "-ex-" + exchangeIds.incrementAndGet());
        var latch = new CountDownLatch(1);
        var connectError = new AtomicReference<Throwable>();
        // DNS-over-TCP precedent: the server closes after the response —
        // a clean EOF, not an error. The handler latches EOF (buffered
        // response bytes stay deliverable; the reader then gets -1
        // immediately) instead of closing the transport, which would
        // discard them.
        var tcpHandler = new ChannelHandler() {
            @Override
            public void onConnect(DataChannel channel) { latch.countDown(); }
            @Override
            public void onRead(DataChannel channel, ByteBuffer data) {
                if (data != null && data.hasRemaining()) pipeline.onRead(channel, data);
            }
            @Override
            public void onWrite(DataChannel channel) { pipeline.onWrite(channel); }
            @Override
            public void onDisconnect(DataChannel channel) {
                pipeline.markEof();
                latch.countDown(); // refused/RST before connect: fail fast
            }
            @Override
            public void onError(DataChannel channel, Throwable cause) {
                connectError.set(cause);
                pipeline.markEof();
                latch.countDown();
            }
        };
        try {
            mgr.registerChannel(svc, dataChannel, tcpHandler);
            socketChannel.connect(server);
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new SocketTimeoutException(
                        "HTTP connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = connectError.get();
            if (error != null) {
                throw new IOException(
                        "HTTP connect failed: " + host + ":" + port + " — " + error.getMessage(), error);
            }
            if (!socketChannel.isConnected()) {
                throw new IOException(
                        "HTTP connect failed (connection closed before established): " + host + ":" + port);
            }

            // The branch-neutral request discipline (Host / Content-Length
            // / Connection: close) the socket branch shares; the response
            // read is the same HttpExchangeCore method the socket branch
            // drives through its SocketHttpTransport.
            HttpExchangeCore.prepareRequest(request, host, port);
            var codec = new HttpProtocolCodec();
            pipeline.send(codec.serializeRequest(request));
            return HttpExchangeCore.readResponse(pipeline, Duration.ofMillis(readTimeoutMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP client exchange interrupted", e);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("HTTP client exchange failed: " + host + ":" + port, e);
        } finally {
            // D-12 order: the response was fully read before we get here
            // (or the read failed) — nothing left to flush; close the
            // transport, the socket, and the registration.
            try { pipeline.close(); } catch (Exception ignored) {}
            try { socketChannel.close(); } catch (Exception ignored) {}
            try { mgr.unregisterChannel(svc); } catch (Exception ignored) {}
        }
    }

    /** Returns the configured server host. */
    public String getHost() { return host; }

    /** Returns the configured server port. */
    public int getPort() { return port; }

    /** Returns the connect budget in milliseconds. */
    public long getConnectTimeoutMs() { return connectTimeoutMs; }

    /** Returns the per-exchange read budget in milliseconds. */
    public long getReadTimeoutMs() { return readTimeoutMs; }

    @Override
    protected HttpRequest[] convertToOutput(Context ctx, HttpResponse... input) {
        // The protocol flows through send(), not consume(); the DP/DF
        // path is a composition hook (raw data received).
        return new HttpRequest[0];
    }

    @Override
    protected HttpResponse[] convertToInput(Context ctx, HttpRequest... output) {
        return new HttpResponse[0];
    }

    /** Per-exchange connection — its own identity in the channel manager. */
    private static final class ExchangeService extends AbstractService<ByteBuffer, ByteBuffer> {
        ExchangeService(String name) {
            super(ByteBuffer.class, ByteBuffer.class,
                    new ServiceDescriptor(name, "HTTP exchange", 100, List.of()));
        }

        @Override
        protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
            return new ByteBuffer[0];
        }

        @Override
        protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
            return new ByteBuffer[0];
        }
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "http-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        public Builder(String h, int p) { this.host = h; this.port = p; }

        public Builder name(String n) { this.name = n; return this; }

        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        /** Bounded connect budget (default 30 s, the D-38 scale). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }

        /** Per-exchange read budget — the overall budget for the whole
         *  response read (default 30 s, the socket branch's parity). */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }

        public HttpClientService build() { return new HttpClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
