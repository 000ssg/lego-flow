package ssg.legoflow.http.server;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpRequestHandler;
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
 * Service-based HTTP server (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking bound
 * {@link ServerSocketChannel} (wrapped in a {@link ServerDataChannel})
 * is registered with the service channel manager and driven by its
 * selector. Each accepted connection gets a per-connection
 * {@code PipelineHttpTransport} (see {@link HttpServerChannelHandler})
 * exposed through a stream view and handed to the branch-neutral
 * {@code HttpExchangeCore.serveExchange} — the same per-connection
 * logic the socket branch's {@code HttpServerHost} runs over raw socket
 * streams (the D-14 "both branches, one core" shape: only the byte
 * source/sink differs). Any {@link HttpRequestHandler} (router,
 * middleware, or lambda) is served.
 *
 * <p><b>Connection semantics</b> (shared with the socket branch): one
 * request per connection — every response carries
 * {@code Connection: close} and the accepted socket is closed after the
 * response is flushed, which is what bounds a client read of a
 * length-less response (the client reads to EOF).
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var server = HttpServerService.builder("127.0.0.1", 0)
 *     .name("http-server")
 *     .handler((ctx, request) -> ssg.legoflow.http.core.HttpResponse.of(
 *             ssg.legoflow.http.core.HttpStatus.OK, "hello"))
 *     .build();
 * server.connect(ctx);
 * int port = server.port();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class HttpServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServerService.class);

    /** Default per-connection read/flush budget: the SERVER read must
     *  outlast the CLIENT's legitimate write-delivery worst case (the
     *  request bytes stuck in the client's outbound queue past a
     *  selector-drain starvation), and the flush-before-close (D-12)
     *  must outlast the writable-event drain starving — both ride the
     *  90 s E2E scale (D-38/D-39, the DNS one-shot + db/mail precedent):
     *  under full parallel-suite load the drain tasks can be starved for
     *  the documented whole-JVM stall regime, and a 30 s budget failed
     *  in exactly that regime. A vanished peer does NOT hold either
     *  budget: the read fails at its deadline and the drain's write
     *  fails fast, latching the transport closed so the flush returns
     *  false at its open check. */
    public static final long DEFAULT_READ_TIMEOUT_MS = 90_000;

    private final String bindHost;
    private final int configuredPort;
    private final HttpRequestHandler requestHandler;
    private final Duration readTimeout;

    private volatile ServerDataChannel serverChannel;
    private volatile HttpServerChannelHandler handler;
    private final AtomicLong requestCount = new AtomicLong(0);

    HttpServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "HTTP Server Service",
                        builder.priority, builder.dependencies));
        this.bindHost = builder.host;
        this.configuredPort = builder.port;
        this.requestHandler = builder.requestHandler;
        this.readTimeout = builder.readTimeout != null
                ? builder.readTimeout : Duration.ofMillis(DEFAULT_READ_TIMEOUT_MS);
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        // Validate the rig BEFORE opening the socket: a connect without a
        // channel manager fails fast with a clear error (and no socket
        // to leak).
        if (ctx.getChannelManager() == null) {
            throw new IllegalStateException(
                    "ChannelManager not configured — the service branch needs a channel manager"
                            + " (context attribute \"channelManager\")");
        }
        try {
            // 1. The service owns the socket: a non-blocking listener.
            var serverSocketChannel = ServerSocketChannel.open();
            serverSocketChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            serverSocketChannel.bind(new InetSocketAddress(bindHost, configuredPort));
            serverSocketChannel.configureBlocking(false);
            var channel = new ServerDataChannel(serverSocketChannel);
            this.serverChannel = channel;

            // 2. Register with the manager; the single handler serves the
            //    accepted connections (the server channel itself never
            //    reads/writes). registerServerChannel does not attach a
            //    handler — add it to the name-keyed pipeline explicitly
            //    (the DNS server-service shape; registering it through a
            //    second path would attach it twice).
            this.handler = new HttpServerChannelHandler(this);
            ctx.registerServerChannel(this, channel);
            var pipeline = ctx.getChannelManager().getChannelPipeline(this);
            if (pipeline != null) {
                pipeline.addLast(handler);
            }
            LOG.info("HTTP server service listening on {}:{}", bindHost, port());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("HTTP server service failed to start", e);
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

    /** Returns the per-connection read/flush timeout. */
    public Duration readTimeout() { return readTimeout; }

    /** The per-connection read/flush timeout in milliseconds. */
    long readTimeoutMs() { return readTimeout.toMillis(); }

    /** Returns the number of requests served since start. */
    public long getRequestCount() { return requestCount.get(); }

    /** Returns the number of live (accepted, in-exchange) connections —
     *  the observable a rig waits on before driving a deterministic
     *  teardown (the accept dispatch is async on the selector thread). */
    public int liveConnections() {
        var h = handler;
        return h == null ? 0 : h.liveConnectionCount();
    }

    /** Counted by the channel handler after a served request. */
    void countRequest() { requestCount.incrementAndGet(); }

    /** Returns the channel handler (after connect). */
    public HttpServerChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the handler is wired during connect");
        }
        return h;
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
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
        private String name = "http-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private Duration readTimeout;

        public Builder(String h, int p, HttpRequestHandler handler) {
            this.host = h;
            this.port = p;
            this.requestHandler = handler;
        }

        public Builder name(String n) { this.name = n; return this; }

        /** Per-connection read/flush timeout (default 90 s, the 90 s
         *  E2E scale — see {@code DEFAULT_READ_TIMEOUT_MS}). */
        public Builder timeout(Duration t) { this.readTimeout = t; return this; }

        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public HttpServerService build() { return new HttpServerService(this); }
    }

    public static Builder builder(String host, int port, HttpRequestHandler handler) {
        return new Builder(host, port, handler);
    }
}
