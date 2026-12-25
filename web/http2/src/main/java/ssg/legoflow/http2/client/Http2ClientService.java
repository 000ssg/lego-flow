package ssg.legoflow.http2.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http2.config.Http2Config;
import ssg.legoflow.http2.frame.Http2Frame;
import ssg.legoflow.http2.frame.Http2FrameCodec;
import ssg.legoflow.http2.frame.Http2FrameType;
import ssg.legoflow.http2.frame.Http2Flags;
import ssg.legoflow.http2.transport.PipelineHttp2Transport;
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
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service-based HTTP/2 (h2c) client (DP/DF/service branch).
 *
 * <p>The protocol core is the shared {@link Http2Client} (request frame
 * construction, response assembly) and {@link ssg.legoflow.http2.connection.
 * Http2Connection} (frame processing) — only the byte source/sink differs
 * from the in-memory path (the D-14 "both branches, one core" shape).
 *
 * <p><b>Multiplexed, persistent connection</b> — the one deliberate
 * divergence from the HTTP/1.1 client service (which opens a fresh
 * per-exchange connection): a single {@link PipelineHttp2Transport}
 * connection is established in {@code connect()} and REUSED across
 * {@link #send} calls. {@code connect()} performs the TCP connect and
 * writes the full client connection preface (24-byte magic + the first
 * SETTINGS frame); the server's SETTINGS arrives through the frame loop
 * and is ACKed automatically by {@code Http2Connection.processFrame}.
 *
 * <p>{@code send(request)} writes the request frames and then reads +
 * processes frames until the request's stream reaches END_STREAM,
 * returning the assembled response. Sequential request/response in this
 * release (the single active stream is the one {@code sendRequest}
 * created); the connection itself is long-lived.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var client = Http2ClientService.builder("127.0.0.1", 8443)
 *     .name("h2-client")
 *     .build();
 * client.connect(ctx);
 * HttpResponse response = client.send(
 *         ssg.legoflow.http.core.HttpRequest.of(
 *                 ssg.legoflow.http.core.HttpMethod.GET, "/hello"));
 * }</pre>
 *
 * @since 0.3.0
 */
public final class Http2ClientService extends AbstractService<HttpResponse, HttpRequest> {

    private static final Logger LOG = LoggerFactory.getLogger(Http2ClientService.class);

    /** Default connect budget (the D-38 30 s policy scale): the async
     *  connect's onConnect dispatch rides the selector loop. A refused
     *  loopback port still fails fast: the manager's EOF path fires
     *  onDisconnect, which releases the latch immediately. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 30_000;

    /** Default per-read-slice budget for the response read: must OUTLAST
     *  the SERVER's legitimate per-exchange worst case (its own 90 s
     *  read/flush budget, D-38/D-39 client-outlasts-server rule) — a
     *  quiet slice is normal on a live connection, only a vanished peer
     *  (EOF/RST) or a closed transport ends the read. */
    public static final long DEFAULT_READ_TIMEOUT_MS = 90_000;

    private static final int RING_INITIAL = 8192;
    private static final int READ_BUFFER_SIZE = 64 * 1024;

    private final String host;
    private final int port;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;
    private final Http2Config config;

    private volatile InetSocketAddress server;
    private volatile SocketChannel socketChannel;
    private volatile PipelineHttp2Transport transport;
    private volatile Http2Client client;
    private final Http2FrameCodec codec = new Http2FrameCodec(Http2FrameCodec.Mode.DECODE);

    Http2ClientService(Builder builder) {
        super(HttpResponse.class, HttpRequest.class,
                new ServiceDescriptor(builder.name, "HTTP/2 Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
        this.config = builder.config;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        if (ctx.getChannelManager() == null) {
            throw new IllegalStateException(
                    "ChannelManager not configured — the service branch needs a channel manager"
                            + " (context attribute \"channelManager\")");
        }
        var mgr = ctx.getChannelManager();
        this.server = new InetSocketAddress(host, port);
        try {
            var sc = SocketChannel.open();
            sc.configureBlocking(false);
            var dataChannel = new TcpDataChannel(sc);
            var pipeline = new PipelineHttp2Transport(dataChannel, RING_INITIAL);
            var latch = new CountDownLatch(1);
            var connectError = new AtomicReference<Throwable>();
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
            mgr.registerChannel(this, dataChannel, tcpHandler);
            sc.connect(server);
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                cleanup(sc, pipeline, mgr);
                throw new SocketTimeoutException(
                        "h2c connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = connectError.get();
            if (error != null) {
                cleanup(sc, pipeline, mgr);
                throw new IOException(
                        "h2c connect failed: " + host + ":" + port + " — " + error.getMessage(), error);
            }
            if (!sc.isConnected()) {
                cleanup(sc, pipeline, mgr);
                throw new IOException(
                        "h2c connect failed (connection closed before established): " + host + ":" + port);
            }

            // The full client connection preface (RFC 9113 §3.5): the
            // 24-byte magic + the first SETTINGS frame, as the first
            // bytes on the wire. h2c advertises :scheme http.
            var client = new Http2Client(config);
            client.connect();
            pipeline.send(client.preface());

            this.socketChannel = sc;
            this.transport = pipeline;
            this.client = client;
            LOG.debug("h2c client connected to {}:{}", host, port);
        } catch (IOException e) {
            // doConnect cannot surface a checked exception — the service
            // branch reports a startup failure as an unchecked exception
            // (the HttpServerService shape), cause intact.
            throw new IllegalStateException(
                    "h2c connect failed: " + host + ":" + port + " — " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("h2c client connect interrupted", e);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    private void cleanup(SocketChannel sc, PipelineHttp2Transport pipeline,
                         ssg.legoflow.service.manager.SelectableChannelManager mgr) {
        try { pipeline.close(); } catch (Exception ignored) {}
        try { sc.close(); } catch (Exception ignored) {}
        try { mgr.unregisterChannel(this); } catch (Exception ignored) {}
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var pipeline = transport;
        var sc = socketChannel;
        if (pipeline != null) {
            try { pipeline.close(); } catch (Exception ignored) {}
        }
        if (sc != null) {
            try { sc.close(); } catch (Exception ignored) {}
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        transport = null;
        socketChannel = null;
        client = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /**
     * Sends a request over the persistent connection and returns the
     * assembled response. Writes the request frames, then reads +
     * processes frames (ACKing the server's SETTINGS/PING and restoring
     * flow-control windows) until the request's stream reaches
     * END_STREAM.
     *
     * @param request the request to send (its URI is used verbatim as the
     *                {@code :path} pseudo-header, origin form)
     * @return the parsed response
     * @throws IOException on a closed connection or a stalled exchange
     *                     outlasting the read budget
     * @since 0.3.0
     */
    public HttpResponse send(HttpRequest request) throws IOException {
        Objects.requireNonNull(request, "request must not be null");
        var pipeline = transport;
        var client = this.client;
        if (pipeline == null || client == null || !pipeline.isOpen()) {
            throw new IllegalStateException("connect() has not been called (or the connection is closed)");
        }

        var out = client.sendRequest(request);
        for (var f : out) {
            pipeline.send(f.encode());
        }
        var stream = client.activeRequestStream();

        var buf = ByteBuffer.allocate(READ_BUFFER_SIZE);
        while (pipeline.isOpen()) {
            buf.clear();
            int n = pipeline.receiveWithTimeout(buf, readTimeoutMs, TimeUnit.MILLISECONDS);
            if (n < 0) {
                if (!pipeline.isOpen() || pipeline.hasReachedEof()) {
                    throw new IOException("h2c connection closed while reading the response");
                }
                continue; // quiet slice on a live connection
            }
            buf.flip();
            for (var frame : codec.decode(buf)) {
                var reply = client.connection().processFrame(frame);
                for (var f : reply) {
                    pipeline.send(f.encode());
                }
                if (frame.streamId() != stream.streamId()) {
                    continue; // not this request's stream
                }
                if (frame.type() == Http2FrameType.RST_STREAM) {
                    throw new IOException("h2c stream " + stream.streamId() + " reset by peer");
                }
                boolean endStream = frame.hasFlag(Http2Flags.END_STREAM);
                if ((frame.type() == Http2FrameType.HEADERS && endStream)
                        || (frame.type() == Http2FrameType.DATA && endStream)) {
                    return client.buildResponse(stream);
                }
            }
        }
        throw new IOException("h2c connection closed while reading the response");
    }

    /** Returns the configured server host. */
    public String getHost() { return host; }

    /** Returns the configured server port. */
    public int getPort() { return port; }

    /** Returns the connect budget in milliseconds. */
    public long getConnectTimeoutMs() { return connectTimeoutMs; }

    /** Returns the per-read-slice budget in milliseconds. */
    public long getReadTimeoutMs() { return readTimeoutMs; }

    @Override
    protected HttpRequest[] convertToOutput(Context ctx, HttpResponse... input) {
        return new HttpRequest[0];
    }

    @Override
    protected HttpResponse[] convertToInput(Context ctx, HttpRequest... output) {
        return new HttpResponse[0];
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "h2-client";
        private List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
        private Http2Config config = Http2Config.h2c();

        public Builder(String h, int p) { this.host = h; this.port = p; }

        public Builder name(String n) { this.name = n; return this; }

        public Builder dependencies(String... d) {
            List<String> list = new java.util.ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        /** Bounded connect budget (default 30 s, the D-38 scale). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }

        /** Per-read-slice budget for the response read (default 90 s,
         *  the D-39 client-outlasts-server scale). */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }

        /** The HTTP/2 configuration (defaults to {@code Http2Config.h2c()}). */
        public Builder config(Http2Config c) { this.config = c; return this; }

        public Http2ClientService build() { return new Http2ClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
