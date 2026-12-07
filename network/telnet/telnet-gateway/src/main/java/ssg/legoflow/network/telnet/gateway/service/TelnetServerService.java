package ssg.legoflow.network.telnet.gateway.service;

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
 * Service-based telnet server (DP/DF/service branch, enforce_dpdf
 * Phase 8).
 *
 * <p>The service owns the listening socket, driven by the channel
 * manager's selector — no acceptor thread of its own: bound,
 * non-blocking {@code ServerSocketChannel} wrapped in a
 * {@link ServerDataChannel}, the manager accepts each client connection
 * and drives it on the same selector. Per-client state (transport,
 * per-client {@code TelnetGateway} over a fresh terminal from
 * {@code TerminalFactory}) is created idempotently by the
 * {@link TelnetServerChannelHandler} (WIP.md D-16) — the identical
 * construction the socket branch's {@code TelnetServer.handleConnection}
 * runs per session, minus the per-session reader thread.
 *
 * @since 0.2.0
 */
public final class TelnetServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(TelnetServerService.class);

    /** Default telnet port (mirrors {@code TelnetServer.Builder}). */
    public static final int DEFAULT_PORT = 23;

    /** Default terminal type for sessions (mirrors {@code TelnetServer.Builder}). */
    public static final String DEFAULT_TERMINAL_TYPE = "vt100";

    private final String host;
    private final int port;
    private final String terminalType;
    private final Consumer<TelnetServerChannelHandler.ClientState> sessionListener;
    private final Consumer<TelnetServerChannelHandler.ClientState> disconnectionListener;

    private volatile TelnetServerChannelHandler handler;
    private volatile ServerDataChannel serverChannel;

    TelnetServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "Telnet Server Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.terminalType = builder.terminalType;
        this.sessionListener = builder.sessionListener;
        this.disconnectionListener = builder.disconnectionListener;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // Fail fast on an unregistered terminal type: terminal modules
            // register with TerminalFactory in a static initializer (e.g.
            // VT100Terminal), so the class must have been loaded. Without
            // this check, every accepted session would die with a logged
            // warning (the socket branch's silent trap).
            if (ssg.legoflow.network.terminals.base.io.TerminalFactory.lookup(terminalType) == null) {
                throw new IllegalArgumentException(
                        "Unknown terminal type: " + terminalType
                        + " — load the terminal module's class to register it (e.g. VT100Terminal)");
            }
            var ssc = ServerSocketChannel.open();
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            ssc.bind(new InetSocketAddress(host, port));
            ssc.configureBlocking(false);
            var server = new ServerDataChannel(ssc);
            this.serverChannel = server;
            ctx.registerServerChannel(this, server);
            var mgr = ctx.getChannelManager();
            mgr.getChannelPipeline(this).addLast(ensureHandler());
            LOG.info("Telnet service server listening on {}:{}", host, localPort());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Telnet service failed to bind: " + host + ":" + port, e);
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
            LOG.debug("Error unregistering telnet server channel", e);
        }
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {
        }
        serverChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Lazily creates the per-client handler (also used by {@link #createChannelHandler}). */
    private TelnetServerChannelHandler ensureHandler() {
        if (handler == null) {
            handler = new TelnetServerChannelHandler(terminalType, sessionListener, disconnectionListener);
        }
        return handler;
    }

    /** The local port this server is bound to (after connect). */
    public int localPort() throws IOException {
        var server = serverChannel;
        if (server == null) throw new IllegalStateException("Telnet service not connected");
        return ((InetSocketAddress) server.getServerSocketChannel().getLocalAddress()).getPort();
    }

    /** The live per-client session states (after connect). */
    public Set<TelnetServerChannelHandler.ClientState> sessions() {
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
        private String terminalType = DEFAULT_TERMINAL_TYPE;
        private Consumer<TelnetServerChannelHandler.ClientState> sessionListener;
        private Consumer<TelnetServerChannelHandler.ClientState> disconnectionListener;
        private String name = "telnet-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        /** The terminal type for sessions (default vt100, like the socket server). */
        public Builder terminalType(String type) { this.terminalType = type; return this; }
        /** Called for each new session (mirrors the socket server's onSession). */
        public Builder onSession(Consumer<TelnetServerChannelHandler.ClientState> listener) {
            this.sessionListener = listener;
            return this;
        }
        /** Called when a session disconnects. */
        public Builder onDisconnected(Consumer<TelnetServerChannelHandler.ClientState> listener) {
            this.disconnectionListener = listener;
            return this;
        }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public TelnetServerService build() { return new TelnetServerService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
