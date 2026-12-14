package ssg.legoflow.database.redis.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.database.redis.transport.PipelineRedisTransport;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Service-based Redis client (DP/DF/service branch, enforce_dpdf Phase 11).
 *
 * <p>The service owns the channel, driven by the channel manager's
 * selector: non-blocking {@code SocketChannel} → {@link TcpDataChannel}
 * → {@link PipelineRedisTransport} (enqueue-only writes — the selector
 * drains, re-queueing on backpressure, so a stalled server cannot pin
 * the caller). The protocol core is the shared {@link RedisClient}:
 * {@code doConnect} attaches the client to the transport (the same
 * {@code RedisTransport} seam the socket branch's
 * {@code RedisClient.connect} uses, only the byte source differs) and,
 * when a password is configured, runs AUTH — the command and its reply
 * park the caller in the transport's ring while the selector thread
 * feeds it (sync-primary design).
 *
 * <p>The stream view's read-wait cap is the service branch's per-read
 * budget ({@code readTimeout}, default 60 s — matching the socket
 * branch's 60 s SO_TIMEOUT/adapter cap, so both branches bound a
 * silent peer identically).
 *
 * <p>Phase 11 rebuilt this class from the stub shape (the socket
 * {@code RedisClient} behind a fake {@code Consumer<Object>} command
 * callback; {@code processOutboundData} discarded the input data and
 * sent a zero-filled array) to the real channel datapath — public API
 * change, PLAN §9 rule 4 (modbus/mysql/pg precedent).
 *
 * @since 0.1.0
 */
public final class RedisClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(RedisClientService.class);

    /** Default connect budget: a refused/unreachable server fails the connect instead of hanging it. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    /** Default per-read budget (matches the socket branch's 60 s SO_TIMEOUT / adapter cap). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 60_000;

    private final String host;
    private final int port;
    private final String password;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile RedisClient client;
    private volatile TcpDataChannel channel;
    private volatile PipelineRedisTransport transport;
    private volatile RedisClientChannelHandler handler;

    RedisClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "Redis Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.password = builder.password;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var ch = new TcpDataChannel(socketChannel);
            var transport = new PipelineRedisTransport(ch);
            this.channel = ch;
            this.transport = transport;

            var handler = new RedisClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);

            ctx.registerChannel(this, ch, handler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "Redis connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("Redis connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core attaches to the transport; a
            // configured AUTH command and its reply park the caller in
            // the ring while the selector thread feeds it (sync-primary
            // design — same shape the pg/mysql branches use for their
            // startup handshakes).
            this.client = new RedisClient(transport, readTimeoutMs);
            if (password != null && !password.isEmpty()) {
                var response = client.execute("AUTH", password);
                if (response instanceof ssg.legoflow.database.redis.protocol.RespType.Error err) {
                    throw new RuntimeException("Redis AUTH failed: " + err.fullMessage());
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Redis client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = client;
        if (c != null) {
            try {
                c.close(); // transport close (the QUIT-style clean close)
            } catch (Exception e) {
                LOG.debug("Redis client disconnect: {}", e.getMessage());
            }
            this.client = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering Redis client channel", e);
        }
        if (transport != null && transport.isOpen()) {
            try {
                transport.close();
            } catch (Exception ignored) {
            }
        }
        transport = null;
        channel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** The attached protocol core (after connect); the full RedisClient operation surface. */
    public RedisClient client() { return client; }

    /** The channel transport (after connect), for advanced use. */
    public PipelineRedisTransport getTransport() { return transport; }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    public ChannelHandler createChannelHandler() {
        if (handler == null) {
            handler = new RedisClientChannelHandler(this);
        }
        return handler;
    }

    // ---- Builder ----

    public static class Builder {
        private final String host;
        private final int port;
        private String password;
        private String name = "redis-client";
        private final List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder password(String pw) { this.password = pw; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            for (String dep : d) { this.dependencies.add(dep); }
            return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        /** Bounded connect budget (a refused/unreachable server must fail, not hang). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }
        /** Per-read budget on the transport's stream view (silent-peer bound). */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }
        public RedisClientService build() { return new RedisClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
