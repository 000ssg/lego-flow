package ssg.legoflow.rpc.grpc.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.rpc.grpc.common.GrpcCallRequest;
import ssg.legoflow.rpc.grpc.common.GrpcCallResult;
import ssg.legoflow.rpc.grpc.common.StatusException;
import ssg.legoflow.rpc.grpc.metadata.Metadata;
import ssg.legoflow.rpc.grpc.protobuf.ProtoMessage;
import ssg.legoflow.rpc.grpc.transport.GrpcEncoding;
import ssg.legoflow.rpc.grpc.transport.GrpcHeaders;
import ssg.legoflow.rpc.grpc.transport.GrpcStatus;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http2.connection.Http2Connection;
import ssg.legoflow.http2.connection.Http2ConnectionPreface;
import ssg.legoflow.http2.connection.Http2Settings;
import ssg.legoflow.http2.frame.Http2Frame;
import ssg.legoflow.http2.frame.Http2FrameCodec;
import ssg.legoflow.http2.frame.Http2Flags;
import ssg.legoflow.http2.frame.Http2FrameType;
import ssg.legoflow.http2.stream.Http2Stream;
import ssg.legoflow.http2.stream.Http2StreamState;
import ssg.legoflow.http2.transport.PipelineHttp2Transport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service-based gRPC client over a REAL h2c (cleartext HTTP/2) TCP
 * connection (DP/DF/service branch).
 *
 * <p>The protocol core is the shared {@link ClientCall} (message-level
 * gRPC framing, header construction, response parsing) and
 * {@link Http2Connection} (frame processing) — only the byte source and
 * sink differ from the in-memory loopback path, which is the D-14
 * "both branches, one core" shape (the HTTP/2 module's
 * {@code Http2Client} / {@code Http2ClientService} split, mirrored for
 * gRPC). The bytes ride the manager-driven datapath: one
 * {@link PipelineHttp2Transport} over the accepted {@code TcpDataChannel},
 * the selector thread feeds the inbound ring, and the calling thread
 * reads slices off it until the call's stream reaches END_STREAM
 * (the {@code Http2ClientService.send} read shape).
 *
 * <p><b>Multiplexed, persistent connection</b> — a single connection is
 * established in {@code connect()} (TCP connect + the full 24-byte
 * client preface + first SETTINGS as the first bytes on the wire,
 * RFC 9113 §3.5) and REUSED across {@link #send} calls; each call rides
 * a fresh stream. Sequential calls in this release (the active stream
 * is the one the last send created), the connection itself is
 * long-lived — the same deliberate divergence the HTTP/1.1 client
 * service makes from one-exchange connections.
 *
 * <p>Completion for a call is the END_STREAM on its stream: a DATA
 * frame (a server that ends the body in the data) or the trailer
 * HEADERS frame (the gRPC norm — a separate HEADERS carrying
 * {@code grpc-status}/{@code grpc-message}); a headers-only stream
 * (trailers-only error response) completes on the first HEADERS with
 * END_STREAM. The response headers and the trailers share the stream's
 * single header block (the HTTP/2 layer appends each HEADERS frame to
 * it), so the result's {@code metadata} is the merged custom view and
 * the status fields are read through the gRPC extraction helpers.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var client = GrpcClientService.builder("127.0.0.1", 51070)
 *     .name("grpc-client")
 *     .build();
 * client.connect(ctx);
 * GrpcCallResult result = client.send(GrpcCallRequest.unary(addMethod, req, metadata));
 * ProtoMessage response = result.message();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class GrpcClientService extends AbstractService<GrpcCallResult, GrpcCallRequest> {

    private static final Logger LOG = LoggerFactory.getLogger(GrpcClientService.class);

    /** Default connect budget (the D-38 30 s policy scale): the async
     *  connect's onConnect dispatch rides the selector loop. A refused
     *  loopback port still fails fast: the manager's EOF path fires
     *  onDisconnect, which releases the latch immediately. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 30_000;

    /** Default per-read-slice budget for the response read: must OUTLAST
     *  the SERVER's legitimate per-exchange worst case (its own 90 s
     *  read/flush budget, the D-38/D-39 client-outlasts-server rule) —
     *  a quiet slice is normal on a live connection, only a vanished
     *  peer (EOF/RST) or a closed transport ends the read. */
    public static final long DEFAULT_READ_TIMEOUT_MS = 90_000;

    private static final int RING_INITIAL = 8192;
    private static final int READ_BUFFER_SIZE = 64 * 1024;

    private final String host;
    private final int port;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile InetSocketAddress server;
    private volatile SocketChannel socketChannel;
    private volatile PipelineHttp2Transport transport;
    private volatile Http2Connection connection;
    /** The stream of the most recent {@link #send} call — the response
     *  for it is read off this stream (sequential calls in this release). */
    private volatile Http2Stream activeStream;
    private final Http2FrameCodec codec = new Http2FrameCodec(Http2FrameCodec.Mode.DECODE);

    GrpcClientService(Builder builder) {
        super(GrpcCallResult.class, GrpcCallRequest.class,
                new ServiceDescriptor(builder.name, "gRPC Client Service",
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
                        "gRPC connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = connectError.get();
            if (error != null) {
                cleanup(sc, pipeline, mgr);
                throw new IOException(
                        "gRPC connect failed: " + host + ":" + port + " — " + error.getMessage(), error);
            }
            if (!sc.isConnected()) {
                cleanup(sc, pipeline, mgr);
                throw new IOException(
                        "gRPC connect failed (connection closed before established): " + host + ":" + port);
            }

            // The full client connection preface (RFC 9113 §3.5): the
            // 24-byte magic + the first SETTINGS frame, as the FIRST
            // bytes on the wire. h2c advertises :scheme http (the gRPC
            // standard headers carry it per call).
            var settings = new Http2Settings();
            settings.set(Http2Settings.ENABLE_PUSH, 0);
            var conn = new Http2Connection(false, settings);
            pipeline.send(Http2ConnectionPreface.createClientPrefaceWithSettings(conn.localSettings()));

            this.socketChannel = sc;
            this.transport = pipeline;
            this.connection = conn;
            LOG.debug("gRPC client connected to {}:{}", host, port);
        } catch (IOException e) {
            // doConnect cannot surface a checked exception — the service
            // branch reports a startup failure as an unchecked exception
            // (the HttpServerService shape), cause intact.
            throw new IllegalStateException(
                    "gRPC connect failed: " + host + ":" + port + " — " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("gRPC client connect interrupted", e);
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
        connection = null;
        activeStream = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /**
     * Sends one gRPC call over the persistent connection and returns
     * the result. All request messages are written UP FRONT (as gRPC
     * length-prefixed frames split into DATA frames, the last carrying
     * END_STREAM), then the loop reads + processes frames until the
     * call's stream reaches END_STREAM (the DATA frame, the trailer
     * HEADERS, or a headers-only stream).
     *
     * @param request the call to send
     * @return the result (status + messages + merged custom metadata)
     * @throws IOException on a closed connection, a stalled exchange
     *                     outlasting the read budget, or a stream reset
     * @since 0.3.0
     */
    public GrpcCallResult send(GrpcCallRequest request) throws IOException {
        Objects.requireNonNull(request, "request must not be null");
        var pipeline = transport;
        var conn = connection;
        if (pipeline == null || conn == null || !pipeline.isOpen()) {
            throw new IllegalStateException("connect() has not been called (or the connection is closed)");
        }

        var options = new CallOptions()
                .authority(host + ":" + port)
                .metadata(request.metadata() != null ? request.metadata() : new Metadata());
        var call = new ClientCall(request.method(), options);

        var stream = conn.streamManager().createStream();
        stream.transitionTo(Http2StreamState.OPEN);
        activeStream = stream;

        var requestFrames = new ArrayList<Http2Frame>();
        var encodedHeaders = conn.encoder().encode(call.buildRequestHeaders());
        requestFrames.add(Http2Frame.headers(stream.streamId(), encodedHeaders,
                request.requestMessages().isEmpty(), true));

        var body = ByteBuffer.wrap(call.encodeRequests(request.requestMessages()));
        if (body.hasRemaining()) {
            int maxFrameSize = conn.localSettings().maxFrameSize();
            while (body.hasRemaining()) {
                int chunkSize = Math.min(body.remaining(), maxFrameSize);
                var chunk = ByteBuffer.allocate(chunkSize);
                for (int i = 0; i < chunkSize; i++) {
                    chunk.put(body.get());
                }
                chunk.flip();
                requestFrames.add(Http2Frame.data(stream.streamId(), chunk, !body.hasRemaining()));
            }
        } else {
            // No request body (unary of empty messages is the common
            // shape): the headers frame already carried END_STREAM.
            stream.transitionTo(Http2StreamState.HALF_CLOSED_LOCAL);
        }
        for (var f : requestFrames) {
            pipeline.send(f.encode());
        }

        var buf = ByteBuffer.allocate(READ_BUFFER_SIZE);
        while (pipeline.isOpen()) {
            buf.clear();
            int n = pipeline.receiveWithTimeout(buf, readTimeoutMs, TimeUnit.MILLISECONDS);
            if (n < 0) {
                if (!pipeline.isOpen() || pipeline.hasReachedEof()) {
                    throw new IOException("gRPC connection closed while reading the response");
                }
                continue; // quiet slice on a live connection
            }
            buf.flip();
            for (var frame : codec.decode(buf)) {
                var reply = conn.processFrame(frame);
                for (var f : reply) {
                    pipeline.send(f.encode());
                }
                if (frame.streamId() != stream.streamId()) {
                    continue; // not this call's stream
                }
                if (frame.type() == Http2FrameType.RST_STREAM) {
                    throw new IOException("gRPC stream " + stream.streamId() + " reset by peer");
                }
                if (frame.hasFlag(Http2Flags.END_STREAM)) {
                    return buildResult(call, stream);
                }
            }
        }
        throw new IOException("gRPC connection closed while reading the response");
    }

    /**
     * Assembles the call result from the completed stream: the gRPC
     * status + message from the trailers, the response encoding (if the
     * server compressed), and the response messages decoded through the
     * shared {@link ClientCall}.
     */
    private GrpcCallResult buildResult(ClientCall call, Http2Stream stream) {
        var h2Headers = stream.headers();

        var status = GrpcHeaders.extractStatus(h2Headers);
        // A response with NO grpc-status at all: the gRPC layer was never
        // completed with a trailer — treat it as OK only on a 200, else
        // surface the HTTP-level failure as UNKNOWN.
        if (h2Headers.get(GrpcHeaders.GRPC_STATUS) == null) {
            String httpStatus = h2Headers.get(GrpcHeaders.STATUS);
            status = ("200".equals(httpStatus)) ? GrpcStatus.OK : GrpcStatus.UNKNOWN;
        }
        var statusMessage = GrpcHeaders.extractMessage(h2Headers);

        List<ProtoMessage> messages = new ArrayList<>();
        if (!status.isError()) {
            var data = stream.getAccumulatedData();
            if (data.hasRemaining()) {
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                var encodingHeader = h2Headers.get(GrpcHeaders.GRPC_ENCODING);
                var encoding = encodingHeader != null
                        ? GrpcEncoding.fromValue(encodingHeader) : GrpcEncoding.IDENTITY;
                call.processResponse(bytes, encoding);
                messages = call.getResponses();
            }
        }

        return new GrpcCallResult(status, statusMessage, messages,
                GrpcHeaders.extractMetadata(h2Headers));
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
    protected GrpcCallRequest[] convertToOutput(Context ctx, GrpcCallResult... input) {
        return new GrpcCallRequest[0];
    }

    @Override
    protected GrpcCallResult[] convertToInput(Context ctx, GrpcCallRequest... output) {
        return new GrpcCallResult[0];
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "grpc-client";
        private List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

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

        public GrpcClientService build() { return new GrpcClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
