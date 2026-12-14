package ssg.legoflow.database.postgresql.server;

import ssg.legoflow.database.postgresql.auth.PgAuthenticator;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ServerDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Service-based PostgreSQL server (DP/DF/service branch, enforce_dpdf
 * Phase 10).
 *
 * <p>The service owns the listening socket, driven by the channel
 * manager's selector — no acceptor thread of its own: bound,
 * non-blocking {@code ServerSocketChannel} wrapped in a
 * {@link ServerDataChannel}, the manager accepts each client connection
 * and drives it on the same selector. Per-client state (a
 * {@code PipelinePgTransport} ring plus the {@link ClientSession} the
 * server's {@code handleConnection} spawns on its own virtual thread —
 * the same construction the socket branch's accept loop runs per
 * connection, minus the self-owned acceptor/reader loop) is created
 * idempotently by the {@link PgServerChannelHandler} (WIP.md D-16).
 *
 * <p>The shared server core is the (unstarted) {@link PgServer} instance
 * exposed by {@link #server()} — the in-memory database, the notification
 * manager and the query executor live there, exactly as in the socket
 * branch; the service branch only replaces the byte path.
 *
 * <p>Pre-Phase-10 this class was a stub: {@code doConnect} started the
 * socket {@code PgServer} (own acceptor loop on 127.0.0.1) behind a fake
 * {@code PgResult} query callback and no real channel datapath. The
 * rewrite is a public API change (the fake callback surface and the
 * port-only {@code builder(int)} are gone — operations run on
 * {@link #server()}, sessions are observed through the handler).
 *
 * @since 0.3.0
 */
public final class PgServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(PgServerService.class);

    /** Default PostgreSQL port (mirrors the socket server's conventions). */
    public static final int DEFAULT_PORT = 5432;

    /**
     * Default per-read wait cap for a session's stream view: parity with
     * the socket branch's 600 s session SO_TIMEOUT — an idle client
     * session survives an hour, a dead one is reclaimed, bounded.
     */
    public static final long DEFAULT_SESSION_READ_WAIT_MS = 600_000;

    private final String host;
    private final int port;
    private final PgAuthenticator authenticator;
    private final long sessionReadWaitMs;
    private final Consumer<PgServerChannelHandler.ClientState> sessionListener;
    private final Consumer<PgServerChannelHandler.ClientState> disconnectionListener;

    private volatile PgServer server;
    private volatile PgServerChannelHandler handler;
    private volatile ServerDataChannel serverChannel;

    PgServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "PostgreSQL Server Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.authenticator = builder.authenticator;
        this.sessionReadWaitMs = builder.sessionReadWaitMs;
        this.sessionListener = builder.sessionListener;
        this.disconnectionListener = builder.disconnectionListener;
        // The shared server core (database, notifications, executor) is
        // created at build time — it is a state container, not a listener:
        // the bind happens in doConnect, and the channel handler (which
        // the pipeline needs) can be created before connect.
        this.server = new PgServer(authenticator);
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // Bind + register the listener. The shared server core (the
            // `server` field) was created at build time and is NOT
            // started: the manager's selector accepts, so the service
            // owns no acceptor loop of its own.
            var ssc = ServerSocketChannel.open();
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            ssc.bind(new InetSocketAddress(host, port));
            ssc.configureBlocking(false);
            var channel = new ServerDataChannel(ssc);
            this.serverChannel = channel;
            ctx.registerServerChannel(this, channel);
            var mgr = ctx.getChannelManager();
            mgr.getChannelPipeline(this).addLast(ensureHandler());
            LOG.info("PostgreSQL service server listening on {}:{}", host, localPort());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "PostgreSQL service failed to bind: " + host + ":" + port, e);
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
        } catch (Exception e) {
            LOG.debug("Error unregistering PostgreSQL server channel", e);
        }
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {
        }
        var s = server;
        if (s != null) {
            s.close(); // stops/claims any session still registered on the core
        }
        serverChannel = null;
        server = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Lazily creates the per-client handler (also used by {@link #createChannelHandler}). */
    private PgServerChannelHandler ensureHandler() {
        if (handler == null) {
            handler = new PgServerChannelHandler(server, sessionReadWaitMs, sessionListener, disconnectionListener);
        }
        return handler;
    }

    /** The shared server core (after connect): database, notifications, executor. */
    public PgServer server() { return server; }

    /** The local port this server is bound to (after connect). */
    public int localPort() throws IOException {
        var channel = serverChannel;
        if (channel == null) throw new IllegalStateException("PostgreSQL service not connected");
        return ((InetSocketAddress) channel.getServerSocketChannel().getLocalAddress()).getPort();
    }

    /** The live per-client session states (after connect). */
    public Set<PgServerChannelHandler.ClientState> sessions() {
        var h = handler;
        return h == null ? Set.of() : h.clientStates();
    }

    /** Accepted client channels currently being served. */
    public Set<DataChannel> clients() {
        var h = handler;
        return h == null ? Set.of() : h.clientChannels();
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    public ChannelHandler createChannelHandler() {
        return ensureHandler();
    }

    public static class Builder {
        private final String host;
        private final int port;
        private PgAuthenticator authenticator; // null = trust auth (the socket branch's default)
        private long sessionReadWaitMs = DEFAULT_SESSION_READ_WAIT_MS;
        private Consumer<PgServerChannelHandler.ClientState> sessionListener;
        private Consumer<PgServerChannelHandler.ClientState> disconnectionListener;
        private String name = "pg-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        /** Authenticator for the startup handshake (null = trust, the default). */
        public Builder authenticator(PgAuthenticator auth) { this.authenticator = auth; return this; }
        /** Per-read wait cap for a session's stream view (silent-client bound, socket-branch parity). */
        public Builder sessionReadWait(long ms) { this.sessionReadWaitMs = ms; return this; }
        /** Called for each new session. */
        public Builder onSession(Consumer<PgServerChannelHandler.ClientState> listener) {
            this.sessionListener = listener;
            return this;
        }
        /** Called when a session disconnects. */
        public Builder onDisconnected(Consumer<PgServerChannelHandler.ClientState> listener) {
            this.disconnectionListener = listener;
            return this;
        }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public PgServerService build() { return new PgServerService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
