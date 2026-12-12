package ssg.legoflow.ftp.server;

import ssg.legoflow.ftp.service.FtpServiceDataHandler;
import ssg.legoflow.ftp.service.ServiceDataConnectionSource;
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
 * Service-based FTP server (DP/DF/service branch, enforce_dpdf Phase
 * 4.6).
 *
 * <p>The service owns the listening socket, driven by the channel
 * manager's selector — no virtual-thread accept loop of its own: bound,
 * non-blocking {@code ServerSocketChannel} wrapped in a
 * {@link ServerDataChannel}, the manager accepts each client control
 * connection and drives it on the same selector. Per-client state
 * (session, command handler, transport, control loop) is created
 * idempotently by the {@link FtpServerServiceHandler} (WIP.md D-16).
 *
 * <p><b>Dual channel (the mapping Phase 4 defines):</b> the control
 * channel rides the service's primary slot; every transfer opens a
 * short-lived <b>auxiliary</b> data channel (passive: a listener
 * advertised in the PASV/EPSV reply; active: a connection to the
 * client's PORT/EPRT address) through the
 * {@link ServiceDataConnectionSource} — the auxiliaries share this
 * service's pipeline without occupying the primary slot (WIP.md Phase
 * 4.5).
 *
 * <p>FTPS (RFC 4217) on the service branch is a recorded follow-up
 * (mid-stream TLS insert via the shared TLS data filter, R-4 shape); a
 * builder that requests FTPS logs a warning and serves plain FTP.
 *
 * @since 0.1.0
 */
public final class FtpServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(FtpServerService.class);

    private final FtpFileSystem fileSystem;
    private final FtpAuthenticator authenticator;
    /** Configuration resolved at construction (builder host/port override the base). */
    private final FtpServerConfig config;

    private volatile FtpServerServiceHandler handler;
    private volatile ServerDataChannel serverChannel;
    private volatile FtpServiceDataHandler dataHandler;
    private volatile ServiceDataConnectionSource dataSource;
    private volatile Consumer<FtpResult> commandCallback;

    /** Result of an FTP operation. */
    public record FtpResult(boolean success, String description) {
        public static FtpResult ok(String desc) { return new FtpResult(true, desc); }
        public static FtpResult error(String msg) { return new FtpResult(false, msg); }
    }

    FtpServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "FTP Server Service", builder.priority, builder.dependencies));
        this.fileSystem = builder.fileSystem;
        this.authenticator = builder.authenticator;
        var base = builder.config != null ? builder.config : FtpServerConfig.defaults();
        this.config = FtpServerConfig.builder()
                .host(builder.host != null ? builder.host : base.host())
                .port(builder.port != null ? builder.port : base.port())
                .passivePortRange(base.passivePortMin(), base.passivePortMax())
                .sessionTimeout(base.sessionTimeout())
                .maxConnections(base.maxConnections())
                .serverName(base.serverName())
                .build();
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            if (config.isFtpsEnabled()) {
                LOG.warn("FTPS configured, but the service branch does not perform the "
                        + "mid-stream control TLS upgrade yet (enforce_dpdf R-4 follow-up) — "
                        + "serving plain FTP");
            }
            var ssc = ServerSocketChannel.open();
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            ssc.bind(new InetSocketAddress(config.host(), config.port()));
            ssc.configureBlocking(false);
            var server = new ServerDataChannel(ssc);
            this.serverChannel = server;
            ctx.registerServerChannel(this, server);
            var mgr = ctx.getChannelManager();
            var pipeline = mgr.getChannelPipeline(this);
            // The per-client control handler and the shared data-channel
            // handler ride the same pipeline; each routes by channel
            // identity (data channels are auxiliaries — WIP.md Phase 4.5).
            // The data handler goes FIRST: for an accepted data client its
            // onConnect installs the bridge before the control handler
            // classifies the channel (isDataChannel).
            var dataHandler = new FtpServiceDataHandler();
            this.dataHandler = dataHandler;
            this.dataSource = new ServiceDataConnectionSource(this, mgr, dataHandler);
            pipeline.addLast(dataHandler);
            pipeline.addLast(ensureHandler());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "FTP server failed to bind: " + config.host() + ":" + config.port(), e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var source = dataSource;
        if (source != null) {
            // Auxiliaries first (WIP.md Phase 4.5 teardown order): a loop
            // mid-transfer fails its data transfer and exits.
            source.closeAll();
            this.dataSource = null;
        }
        var h = handler;
        if (h != null) {
            h.stopAll(); // flushes final replies (D-12), closes client transports
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterServerChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering FTP server channel", e);
        }
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {}
        serverChannel = null;
        dataHandler = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Lazily creates the per-client control handler (also used by {@link #createChannelHandler}). */
    private FtpServerServiceHandler ensureHandler() {
        if (handler == null) {
            var dh = dataHandler;
            if (dh == null) {
                throw new IllegalStateException("FTP server service not connected");
            }
            handler = new FtpServerServiceHandler(this, config, fileSystem, authenticator, dh);
        }
        return handler;
    }

    /** The auxiliary data-connection source (after connect), for the per-client command handlers. */
    public ServiceDataConnectionSource getDataSource() { return dataSource; }

    /** The local port this server is bound to (after connect). */
    public int localPort() throws IOException {
        var server = serverChannel;
        if (server == null) throw new IllegalStateException("FTP server service not connected");
        return ((InetSocketAddress) server.getServerSocketChannel().getLocalAddress()).getPort();
    }

    /** Accepted client control channels currently being served. */
    public Set<DataChannel> clients() {
        var h = handler;
        return h == null ? Set.of() : h.clientChannels();
    }

    /** The resolved server configuration. */
    public FtpServerConfig getConfig() { return config; }

    public void setCommandCallback(Consumer<FtpResult> cb) { this.commandCallback = cb; }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
        for (ByteBuffer buf : input) {
            try {
                if (buf != null && buf.hasRemaining()) {
                    var cb = commandCallback;
                    if (cb != null) cb.accept(FtpResult.ok("FTP data received"));
                }
            } catch (Exception e) {
                ctx.handleError(e);
            }
        }
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    public ChannelHandler createChannelHandler() {
        return ensureHandler();
    }

    public static class Builder {
        private String name = "ftp-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private String host;
        private Integer port;
        private FtpFileSystem fileSystem = new InMemoryFileSystem();
        private FtpAuthenticator authenticator = FtpAuthenticator.acceptAll();
        private FtpServerConfig config;

        /** Bind host (overrides the config's host). */
        public Builder host(String h) { this.host = h; return this; }
        /** Bind port (0 for ephemeral; overrides the config's port). */
        public Builder port(int p) { this.port = p; return this; }
        /** The virtual filesystem to serve. */
        public Builder fileSystem(FtpFileSystem fs) { this.fileSystem = fs; return this; }
        /** The authenticator (accept-all by default). */
        public Builder authenticator(FtpAuthenticator a) { this.authenticator = a; return this; }
        /** Base configuration (timeouts, passive port range, server name). */
        public Builder config(FtpServerConfig c) { this.config = c; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public FtpServerService build() { return new FtpServerService(this); }
    }

    public static Builder builder() { return new Builder(); }
}
