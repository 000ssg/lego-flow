package ssg.legoflow.http2.server;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpRequestHandler;
import ssg.legoflow.http2.config.Http2Config;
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
 * Service-based HTTP/2 (h2c) server (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle exactly as
 * {@code HttpServerService} does: a non-blocking bound
 * {@link ServerSocketChannel} (wrapped in a {@link ServerDataChannel})
 * is registered with the service channel manager and driven by its
 * selector. Each accepted connection gets a per-connection
 * {@code PipelineHttp2Transport} and a {@code Http2Connection} and is
 * served by a long-lived frame loop on a virtual thread (see
 * {@link Http2ServerChannelHandler}) — HTTP/2 multiplexes many request
 * streams over ONE connection, so the connection stays open and serves
 * requests until the peer (or the service) closes it. This is the one
 * deliberate divergence from the HTTP/1.1 service branch, which closes
 * each connection after a single exchange.
 *
 * <p>Any {@link HttpRequestHandler} (router, middleware, or lambda) is
 * served through a no-op {@code SimpleHttpContext}.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var server = Http2ServerService.builder("127.0.0.1", 0)
 *     .name("h2-server")
 *     .handler((ctx, request) -> ssg.legoflow.http.core.HttpResponse.of(
 *             ssg.legoflow.http.core.HttpStatus.OK, "hello"))
 *     .build();
 * server.connect(ctx);
 * int port = server.port();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class Http2ServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(Http2ServerService.class);

    /** Default per-read/flush budget: the SERVER read slice must
     *  outlast the CLIENT's legitimate write-delivery worst case, and the
     *  flush-before-close (D-12) must outlast the writable-event drain
     *  starving — both ride the 90 s E2E scale (D-38/D-39). Unlike the
     *  one-exchange HTTP/1.1 server this budget is PER READ SLICE, not
     *  per connection: a quiet slice on a live multiplexed connection is
     *  normal (the loop just reads the next slice) and the connection
     *  outlives many of them. A vanished peer does NOT hold the budget:
     *  the read fails at its deadline (or the transport is closed by
     *  {@code stopAll}) and the loop exits. */
    public static final long DEFAULT_READ_TIMEOUT_MS = 90_000;

    private final String bindHost;
    private final int configuredPort;
    private final HttpRequestHandler requestHandler;
    private final Http2Config config;
    private final Duration readTimeout;

    private volatile ServerDataChannel serverChannel;
    private volatile Http2ServerChannelHandler handler;
    private final AtomicLong requestCount = new AtomicLong(0);

    Http2ServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "HTTP/2 Server Service",
                        builder.priority, builder.dependencies));
        this.bindHost = builder.host;
        this.configuredPort = builder.port;
        this.requestHandler = builder.requestHandler;
        this.config = builder.config;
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

            this.handler = new Http2ServerChannelHandler(this);
            ctx.registerServerChannel(this, channel);
            var pipeline = ctx.getChannelManager().getChannelPipeline(this);
            if (pipeline != null) {
                pipeline.addLast(handler);
            }
            LOG.info("HTTP/2 server service listening on {}:{}", bindHost, port());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("HTTP/2 server service failed to start", e);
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

    /** Returns the handler this service dispatches to. */
    public HttpRequestHandler getRequestHandler() { return requestHandler; }

    /** Returns the HTTP/2 configuration in effect. */
    public Http2Config getConfig() { return config; }

    /** Returns the per-read/flush timeout. */
    public Duration readTimeout() { return readTimeout; }

    /** Returns the per-read/flush timeout in milliseconds. */
    long readTimeoutMs() { return readTimeout.toMillis(); }

    /** Returns the number of requests served since start. */
    public long getRequestCount() { return requestCount.get(); }

    /** Returns the number of live (accepted, in-exchange) connections. */
    public int liveConnections() {
        var h = handler;
        return h == null ? 0 : h.liveConnectionCount();
    }

    /** Counted by the channel handler after a served request. */
    void countRequest() { requestCount.incrementAndGet(); }

    /** Returns the channel handler (after connect). */
    public Http2ServerChannelHandler createChannelHandler() {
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
        private final HttpRequestHandler requestHandler;
        private String name = "h2-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private Duration readTimeout;
        private Http2Config config = Http2Config.defaults();

        public Builder(String h, int p, HttpRequestHandler handler) {
            this.host = h;
            this.port = p;
            this.requestHandler = handler;
        }

        public Builder name(String n) { this.name = n; return this; }

        /** Per-read/flush timeout (default 90 s, the 90 s E2E scale). */
        public Builder timeout(Duration t) { this.readTimeout = t; return this; }

        /** The HTTP/2 configuration (defaults to {@code Http2Config.defaults()}). */
        public Builder config(Http2Config c) { this.config = c; return this; }

        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public Http2ServerService build() { return new Http2ServerService(this); }
    }

    public static Builder builder(String host, int port, HttpRequestHandler handler) {
        return new Builder(host, port, handler);
    }
}
