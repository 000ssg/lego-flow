package ssg.legoflow.rpc.grpc.server;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ServerDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Service-based gRPC server over a REAL h2c (cleartext HTTP/2) TCP
 * listener (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle exactly as
 * {@code HttpServerService} / {@code Http2ServerService} do: a
 * non-blocking bound {@link ServerSocketChannel} (wrapped in a
 * {@link ServerDataChannel}) is registered with the service channel
 * manager and driven by its selector. Each accepted connection gets a
 * per-connection {@code PipelineHttp2Transport} and an
 * {@code Http2Connection} and is served by a long-lived frame loop on
 * a virtual thread (see {@link GrpcServerChannelHandler}) — HTTP/2
 * multiplexes many request streams over ONE connection, so the
 * connection stays open and serves calls until the peer (or the
 * service) closes it.
 *
 * <p>The protocol core is the shared {@link GrpcServer} (registry,
 * interceptor chain, dispatch for all four call types, message-level
 * gRPC framing) — the channel handler feeds it the completed request
 * stream ({@code :path}, the accumulated DATA as the gRPC-framed body,
 * the header metadata) and writes the returned
 * {@link GrpcServer.ServerCallResult} back as the gRPC response shape:
 * HEADERS (200, application/grpc) + DATA + a trailer HEADERS carrying
 * {@code grpc-status}/{@code grpc-message}, or a trailers-only HEADERS
 * on error. Any request that is not gRPC (a missing
 * {@code :path} or a non-{@code application/grpc} content-type) is
 * rejected with a trailers-only INTERNAL — the server fails loudly
 * rather than guessing.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var server = GrpcServerService.builder("127.0.0.1", 0, grpcServer)
 *     .name("grpc-server")
 *     .build();
 * server.connect(ctx);
 * int port = server.port();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class GrpcServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(GrpcServerService.class);

    /** Default per-read/flush budget: the SERVER read slice must
     *  outlast the CLIENT's legitimate write-delivery worst case, and
     *  the flush-before-close must outlast the writable-event drain
     *  starving — both ride the 90 s E2E scale (D-38/D-39). As with the
     *  HTTP/2 service this budget is PER READ SLICE, not per
     *  connection: a quiet slice on a live multiplexed connection is
     *  normal (the loop reads the next slice) and the connection
     *  outlives many of them. A vanished peer does NOT hold the budget:
     *  the read fails at its deadline (or the transport is closed by
     *  {@code stopAll}) and the loop exits. */
    public static final long DEFAULT_READ_TIMEOUT_MS = 90_000;

    private final String bindHost;
    private final int configuredPort;
    private final GrpcServer grpcServer;
    private final Duration readTimeout;

    private volatile ServerDataChannel serverChannel;
    private volatile GrpcServerChannelHandler handler;
    private final AtomicLong requestCount = new AtomicLong(0);

    GrpcServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "gRPC Server Service",
                        builder.priority, builder.dependencies));
        this.bindHost = builder.host;
        this.configuredPort = builder.port;
        this.grpcServer = builder.grpcServer;
        this.readTimeout = builder.readTimeout != null
                ? builder.readTimeout : Duration.ofMillis(DEFAULT_READ_TIMEOUT_MS);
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
        try {
            var serverSocketChannel = ServerSocketChannel.open();
            serverSocketChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            serverSocketChannel.bind(new InetSocketAddress(bindHost, configuredPort));
            serverSocketChannel.configureBlocking(false);
            var channel = new ServerDataChannel(serverSocketChannel);
            this.serverChannel = channel;

            this.handler = new GrpcServerChannelHandler(this);
            ctx.registerServerChannel(this, channel);
            var pipeline = ctx.getChannelManager().getChannelPipeline(this);
            if (pipeline != null) {
                pipeline.addLast(handler);
            }
            LOG.info("gRPC server service listening on {}:{}", bindHost, port());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("gRPC server service failed to start", e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var h = handler;
        if (h != null) {
            h.stopAll();
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterServerChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (serverChannel != null) {
                serverChannel.close();
            }
        } catch (Exception ignored) {}
        serverChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the port the service is listening on, or -1 before connect. */
    public int port() {
        var channel = serverChannel;
        if (channel == null) {
            return -1;
        }
        try {
            return ((InetSocketAddress) channel.getServerSocketChannel().getLocalAddress()).getPort();
        } catch (Exception e) {
            return -1;
        }
    }

    /** Returns the actual bound address (useful when binding to port 0). */
    public InetSocketAddress boundAddress() {
        var channel = serverChannel;
        if (channel == null) {
            return null;
        }
        try {
            return (InetSocketAddress) channel.getServerSocketChannel().getLocalAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns the gRPC server this service dispatches to. */
    public GrpcServer getGrpcServer() { return grpcServer; }

    /** Returns the per-read/flush timeout. */
    public Duration readTimeout() { return readTimeout; }

    /** Returns the per-read/flush timeout in milliseconds. */
    long readTimeoutMs() { return readTimeout.toMillis(); }

    /** Returns the number of calls served since start. */
    public long getRequestCount() { return requestCount.get(); }

    /** Returns the number of live (accepted, in-exchange) connections. */
    public int liveConnections() {
        var h = handler;
        return h == null ? 0 : h.liveConnectionCount();
    }

    /** Counted by the channel handler after a served call. */
    void countRequest() { requestCount.incrementAndGet(); }

    /** Returns the channel handler (after connect). */
    public GrpcServerChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the handler is wired during connect");
        }
        return h;
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume().
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final String host;
        private final int port;
        private final GrpcServer grpcServer;
        private String name = "grpc-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private Duration readTimeout;

        public Builder(String h, int p, GrpcServer server) {
            this.host = h;
            this.port = p;
            this.grpcServer = server;
        }

        public Builder name(String n) { this.name = n; return this; }

        /** Per-read/flush timeout (default 90 s, the 90 s E2E scale). */
        public Builder timeout(Duration t) { this.readTimeout = t; return this; }

        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public GrpcServerService build() { return new GrpcServerService(this); }
    }

    public static Builder builder(String host, int port, GrpcServer server) {
        return new Builder(host, port, server);
    }
}
