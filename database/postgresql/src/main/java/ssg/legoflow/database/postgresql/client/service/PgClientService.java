package ssg.legoflow.database.postgresql.client.service;

import ssg.legoflow.database.postgresql.client.PgClient;
import ssg.legoflow.database.postgresql.client.PgConnection;
import ssg.legoflow.database.postgresql.transport.PipelinePgTransport;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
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
 * Service-based PostgreSQL client (DP/DF/service branch, enforce_dpdf
 * Phase 10).
 *
 * <p>The service owns the channel, driven by the channel manager's
 * selector: non-blocking {@code SocketChannel} → {@link TcpDataChannel}
 * → {@link PipelinePgTransport} (enqueue-only writes — the selector
 * drains, re-queueing on backpressure, so a stalled server cannot pin
 * the caller). The protocol core is the shared {@link PgClient}:
 * {@code doConnect} attaches {@link PgConnection} to the transport (the
 * same {@code PgTransport} seam the socket branch's
 * {@code PgClient.connect} uses, only the byte source differs) and runs
 * the startup handshake — the response reads park the caller in the
 * transport's ring while the selector thread feeds it, and the
 * auth responses flow through the transport's write queue.
 *
 * <p>The stream view's read-wait cap is the service branch's per-read
 * budget ({@code readTimeout}, default 60 s — matching the socket
 * branch's 60 s SO_TIMEOUT/adapter cap, so both branches bound a
 * silent peer identically).
 *
 * @since 0.3.0
 */
public final class PgClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(PgClientService.class);

    /** Default connect budget: a refused/unreachable server fails the connect instead of hanging it. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    /** Default per-read budget (matches the socket branch's 60 s SO_TIMEOUT / adapter cap). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 60_000;

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final String database;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile PgClient client;
    private volatile TcpDataChannel channel;
    private volatile PipelinePgTransport transport;
    private volatile PgClientChannelHandler handler;

    PgClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "PostgreSQL Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.username = builder.username;
        this.password = builder.password;
        this.database = builder.database;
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
            var transport = new PipelinePgTransport(ch);
            this.channel = ch;
            this.transport = transport;

            var handler = new PgClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);

            ctx.registerChannel(this, ch, handler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "PostgreSQL connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("PostgreSQL connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core attaches to the transport; the
            // startup handshake reads park the caller in the ring while
            // the selector thread feeds it (sync-primary design).
            var conn = new PgConnection(transport, readTimeoutMs);
            conn.startup(username, database, password);
            this.client = new PgClient(conn, transport);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "PostgreSQL client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = client;
        if (c != null) {
            try {
                c.close(); // Terminate + stream/transport close
            } catch (Exception e) {
                LOG.debug("PostgreSQL client disconnect: {}", e.getMessage());
            }
            this.client = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering PostgreSQL client channel", e);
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

    /** The attached protocol core (after connect); the full PgClient operation surface. */
    public PgClient client() { return client; }

    /** The channel transport (after connect), for advanced use. */
    public PipelinePgTransport getTransport() { return transport; }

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
            handler = new PgClientChannelHandler(this);
        }
        return handler;
    }

    public static class Builder {
        private final String host; private final int port;
        private String username = "postgres";
        private String password;
        private String database;
        private String name = "pg-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder username(String u) { this.username = u; return this; }
        public Builder password(String p) { this.password = p; return this; }
        public Builder database(String db) { this.database = db; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        /** Bounded connect budget (a refused/unreachable server must fail, not hang). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }
        /** Per-read budget on the transport's stream view (silent-peer bound). */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }
        public PgClientService build() { return new PgClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
