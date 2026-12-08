package ssg.legoflow.email.smtp.service;

import ssg.legoflow.email.smtp.server.MessageStore;
import ssg.legoflow.email.smtp.server.RelayConfig;
import ssg.legoflow.email.smtp.server.SmtpHandler;
import ssg.legoflow.email.smtp.server.SmtpServer;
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
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Service-based SMTP server (DP/DF/service branch, enforce_dpdf
 * Phase 12).
 *
 * <p>The service owns the listening socket, driven by the channel
 * manager's selector — no acceptor thread of its own: bound,
 * non-blocking {@code ServerSocketChannel} wrapped in a
 * {@link ServerDataChannel}, the manager accepts each client connection
 * and drives it on the same selector. Per-client state (a
 * {@code PipelineSmtpTransport} ring plus the session the shared core's
 * {@code handleConnection} builds and runs on its own virtual thread —
 * the same construction the socket branch's accept loop runs per
 * connection, minus the self-owned acceptor) is created idempotently by
 * the {@link SmtpServerChannelHandler} (WIP.md D-16).
 *
 * <p>The shared server core is the (unstarted) {@link SmtpServer}
 * instance exposed by {@link #server()} — the handler, message store
 * and relay config live there, exactly as in the socket branch; the
 * service branch only replaces the byte path. TLS is plaintext-only on
 * this branch (the mid-stream STARTTLS upgrade is socket-branch only —
 * the documented R-4 gap): service-branch sessions never advertise
 * STARTTLS.
 *
 * @since 0.3.0
 */
public final class SmtpServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(SmtpServerService.class);

    /**
     * Default per-read wait cap for a session's stream view: parity with
     * the socket branch's 600 s session SO_TIMEOUT — an idle client
     * session survives an hour, a dead one is reclaimed, bounded.
     */
    public static final long DEFAULT_SESSION_READ_WAIT_MS = 600_000;

    private final String host;
    private final int port;
    private final long sessionReadWaitMs;
    private final Consumer<SmtpServerChannelHandler.ClientState> sessionListener;
    private final Consumer<SmtpServerChannelHandler.ClientState> disconnectionListener;

    private volatile SmtpServer server;
    private volatile SmtpServerChannelHandler handler;
    private volatile ServerDataChannel serverChannel;

    SmtpServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "SMTP Server Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.sessionReadWaitMs = builder.sessionReadWaitMs;
        this.sessionListener = builder.sessionListener;
        this.disconnectionListener = builder.disconnectionListener;
        // The shared server core is created at build time — it is a state
        // container, not a listener: the bind happens in doConnect, and
        // the channel handler (which the pipeline needs) can be created
        // before connect. Port 0: the service owns its own listening
        // channel; the core's acceptor is never started.
        this.server = new SmtpServer(host, 0);
        this.server.setMessageStore(builder.messageStore);
        if (builder.handler != null) {
            this.server.setHandler(builder.handler);
        }
        if (builder.relayConfig != null) {
            this.server.setRelayConfig(builder.relayConfig);
        }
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
            LOG.info("SMTP service server listening on {}:{}", host, localPort());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "SMTP service failed to bind: " + host + ":" + port, e);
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
            LOG.debug("Error unregistering SMTP server channel", e);
        }
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {
        }
        var s = server;
        if (s != null) {
            s.close(); // closes any session still registered on the core
        }
        serverChannel = null;
        server = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Lazily creates the per-client handler (also used by {@link #createChannelHandler}). */
    private SmtpServerChannelHandler ensureHandler() {
        if (handler == null) {
            handler = new SmtpServerChannelHandler(server, sessionReadWaitMs, sessionListener, disconnectionListener);
        }
        return handler;
    }

    /** The shared server core (after connect): handler, store, relay config. */
    public SmtpServer server() { return server; }

    /** The local port this server is bound to (after connect). */
    public int localPort() throws IOException {
        var channel = serverChannel;
        if (channel == null) throw new IllegalStateException("SMTP service not connected");
        return ((InetSocketAddress) channel.getServerSocketChannel().getLocalAddress()).getPort();
    }

    /** The live per-client session states (after connect). */
    public Set<SmtpServerChannelHandler.ClientState> sessions() {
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
        private final MessageStore messageStore;
        private SmtpHandler handler; // null = SmtpHandler.acceptAll() (the core's default)
        private RelayConfig relayConfig; // null = RelayConfig.openRelay() (the core's default)
        private long sessionReadWaitMs = DEFAULT_SESSION_READ_WAIT_MS;
        private Consumer<SmtpServerChannelHandler.ClientState> sessionListener;
        private Consumer<SmtpServerChannelHandler.ClientState> disconnectionListener;
        private String name = "smtp-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(String host, int port, MessageStore messageStore) {
            this.host = host;
            this.port = port;
            this.messageStore = Objects.requireNonNull(messageStore, "messageStore");
        }
        /** Delivery policy (absent = {@code SmtpHandler.acceptAll()}). */
        public Builder handler(SmtpHandler h) { this.handler = h; return this; }
        /** Relay restrictions (absent = {@code RelayConfig.openRelay()}). */
        public Builder relayConfig(RelayConfig rc) { this.relayConfig = rc; return this; }
        /** Per-read wait cap for a session's stream view (silent-client bound, socket-branch parity). */
        public Builder sessionReadWait(long ms) { this.sessionReadWaitMs = ms; return this; }
        /** Called for each new session. */
        public Builder onSession(Consumer<SmtpServerChannelHandler.ClientState> listener) {
            this.sessionListener = listener;
            return this;
        }
        /** Called when a session disconnects. */
        public Builder onDisconnected(Consumer<SmtpServerChannelHandler.ClientState> listener) {
            this.disconnectionListener = listener;
            return this;
        }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public SmtpServerService build() { return new SmtpServerService(this); }
    }

    public static Builder builder(String host, int port, MessageStore messageStore) {
        return new Builder(host, port, messageStore);
    }
}
