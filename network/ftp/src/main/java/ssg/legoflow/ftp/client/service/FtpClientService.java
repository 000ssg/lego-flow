package ssg.legoflow.ftp.client.service;

import ssg.legoflow.ftp.client.FtpClient;
import ssg.legoflow.ftp.client.FtpClientConfig;
import ssg.legoflow.ftp.service.FtpServiceDataHandler;
import ssg.legoflow.ftp.service.ServiceDataConnectionSource;
import ssg.legoflow.ftp.transport.PipelineFtpTransport;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Service-based FTP client (DP/DF/service branch, enforce_dpdf Phase
 * 4.6).
 *
 * <p>The service owns the <b>control</b> channel, driven by the channel
 * manager's selector: non-blocking {@code SocketChannel} →
 * {@link TcpDataChannel} → {@link PipelineFtpTransport} (enqueue-only
 * writes — the selector drains, re-queueing on backpressure, so a stalled
 * server cannot pin the caller). The protocol core is the shared
 * {@link FtpClient}: {@code doConnect} wires it onto the transport's
 * stream view through {@link FtpClient#attach} — the same seam the socket
 * branch uses, only the byte source differs.
 *
 * <p><b>Dual channel (the mapping Phase 4 defines):</b> the control
 * channel is the service's primary slot; every transfer opens a
 * short-lived <b>auxiliary</b> data channel (passive: a connectable
 * channel to the advertised port; active: a listener the server connects
 * to) through the {@link ServiceDataConnectionSource} — the auxiliaries
 * share this service's pipeline without occupying the primary slot
 * (WIP.md Phase 4.5).
 *
 * <p>FTPS (RFC 4217) on the service branch is a recorded follow-up
 * (mid-stream TLS insert via the shared TLS data filter, R-4 shape) — the
 * socket-branch {@code FtpsHandler} is the current control-upgrade path.
 *
 * @since 0.1.0
 */
public final class FtpClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(FtpClientService.class);

    /**
     * Control-channel connect budget (D-31 load-tolerance policy, CI run
     * 130688521811): a rejected/unreachable server fails the connect
     * instead of hanging it, but the wall-clock budget must outlast the
     * whole-JVM stall regime of full-graph CI load — 5 s was the smallest
     * real-time budget in the module and the same scale that D-31 showed
     * breaking under `--parallel` load. The socket-branch client connects
     * with 10 s on a healthy loopback; 30 s matches the D-31 exchange
     * scale. A genuinely dead peer still fails fast via the connect-error
     * path (takeConnectError), not via this budget.
     */
    private static final long CONNECT_WAIT_MS = 30_000;

    private final String host;
    private final int port;
    private final FtpClientConfig config;
    private volatile Consumer<FtpResult> responseCallback;

    private volatile FtpClient client;
    private volatile TcpDataChannel controlChannel;
    private volatile PipelineFtpTransport controlTransport;
    private volatile FtpClientChannelHandler handler;
    private volatile FtpServiceDataHandler dataHandler;
    private volatile ServiceDataConnectionSource dataSource;

    /** Result of an FTP operation. */
    public record FtpResult(boolean success, String operation, ByteBuffer payload) {
        public static FtpResult ok(String op, ByteBuffer data) { return new FtpResult(true, op, data); }
        public static FtpResult error(String msg) { return new FtpResult(false, null, null); }
    }

    FtpClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "FTP Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.config = builder.config;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var channel = new TcpDataChannel(socketChannel);
            var transport = new PipelineFtpTransport(channel);
            this.controlChannel = channel;
            this.controlTransport = transport;

            var dataHandler = new FtpServiceDataHandler();
            this.dataHandler = dataHandler;
            var handler = new FtpClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);
            // Channel-identity discipline: the pipeline also carries the
            // per-transfer data channels — this handler must act on the
            // control channel only.
            handler.setControlChannel(channel);

            // Primary slot for the control channel; the data handler rides
            // the same pipeline and routes per-transfer channels by identity.
            ctx.registerChannel(this, channel, handler);
            ctx.getChannelManager().getChannelPipeline(this).addLast(dataHandler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "FTP connect timeout after " + CONNECT_WAIT_MS + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("FTP connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core attaches to the transport's stream
            // view; per-transfer data channels come from the auxiliary source.
            var source = new ServiceDataConnectionSource(this, ctx.getChannelManager(), dataHandler);
            this.dataSource = source;
            this.client = new FtpClient(config);
            client.attach(transport, source);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "FTP client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = client;
        if (c != null) {
            try {
                c.disconnect(); // QUIT (if logged in) + closes the control transport
            } catch (IOException e) {
                LOG.debug("FTP client disconnect: {}", e.getMessage());
            }
            this.client = null;
        }
        var source = dataSource;
        if (source != null) {
            // Auxiliaries go first (WIP.md Phase 4.5 teardown order): the
            // primary unregister below removes the shared pipeline entry.
            source.closeAll();
            this.dataSource = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering FTP client channel", e);
        }
        controlTransport = null;
        controlChannel = null;
        handler = null;
        dataHandler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** The attached protocol core (after connect); the full FTP command surface. */
    public FtpClient getClient() { return client; }

    /** The control-channel transport (after connect), for advanced use. */
    public PipelineFtpTransport getControlTransport() { return controlTransport; }

    /** The auxiliary data-connection source (after connect), for advanced use. */
    public ServiceDataConnectionSource getDataSource() { return dataSource; }

    public void setResponseCallback(Consumer<FtpResult> cb) { this.responseCallback = cb; }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        for (ByteBuffer buf : input) {
            try { if (buf != null && buf.hasRemaining()) processInbound(buf); }
            catch (Exception e) { ctx.handleError(e); }
        }
        return new ByteBuffer[0];
    }

    @Override protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    private void processInbound(ByteBuffer data) {
        if (responseCallback != null) responseCallback.accept(FtpResult.ok("ftp", data.asReadOnlyBuffer()));
    }

    public ChannelHandler createChannelHandler() {
        if (handler == null) {
            handler = new FtpClientChannelHandler(this);
        }
        return handler;
    }

    public static class Builder {
        private final String host;
        private final int port;
        private FtpClientConfig config = FtpClientConfig.defaults();
        private String name = "ftp-client";
        private List<String> dependencies = List.of();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        /** Client configuration (timeouts, buffer size, default passive mode). */
        public Builder config(FtpClientConfig config) { this.config = config; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public FtpClientService build() { return new FtpClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
