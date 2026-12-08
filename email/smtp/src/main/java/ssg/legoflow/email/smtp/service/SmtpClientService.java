package ssg.legoflow.email.smtp.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.email.smtp.client.SmtpClient;
import ssg.legoflow.email.smtp.client.SmtpClientConfig;
import ssg.legoflow.email.smtp.client.SmtpConnection;
import ssg.legoflow.email.smtp.transport.PipelineSmtpTransport;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Service-based SMTP client (DP/DF/service branch, enforce_dpdf Phase 12).
 *
 * <p>The service owns the channel, driven by the channel manager's
 * selector: non-blocking {@code SocketChannel} → {@link TcpDataChannel}
 * → {@link PipelineSmtpTransport} (enqueue-only writes — the selector
 * drains, re-queueing on backpressure, so a stalled server cannot pin
 * the caller). The protocol core is the shared {@link SmtpClient}:
 * {@code doConnect} establishes the connection over the transport —
 * greeting, EHLO, and (when credentials are configured) the SASL
 * exchange — which parks the caller in the transport's ring while the
 * selector thread feeds it (sync-primary design, the same shape the
 * pg/mysql/redis branches use for their startup handshakes).
 *
 * <p>TLS is plaintext-only on this branch: the mid-stream STARTTLS
 * upgrade is socket-branch only (the documented R-4 gap — the socket
 * {@code SmtpClient} keeps real STARTTLS/IMPLICIT). The stream view's
 * read-wait cap is the service branch's per-read budget
 * ({@code readTimeout}, default 60 s — matching the socket branch's
 * 60 s SO_TIMEOUT from the same config, so both branches bound a
 * silent peer identically).
 *
 * <p>Phase 12 rebuilt this class from the stub shape (the socket
 * {@code SmtpClient} behind a fake {@code Consumer<SmtpSendResult>}
 * callback; {@code processInboundData} sent a hardcoded
 * {@code default@example.com} mail) to the real channel datapath —
 * public API change, PLAN §9 rule 4 (modbus/mysql/pg/redis precedent).
 *
 * @since 0.1.0
 */
public final class SmtpClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(SmtpClientService.class);

    /** Default connect budget: a refused/unreachable server fails the connect instead of hanging it. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    /** Default per-read budget (matches the socket branch's 60 s SO_TIMEOUT / adapter cap). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 60_000;

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final String authMechanism;
    private final String localHostname;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile SmtpClient client;
    private volatile TcpDataChannel channel;
    private volatile PipelineSmtpTransport transport;
    private volatile SmtpClientChannelHandler handler;

    SmtpClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "SMTP Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.username = builder.username;
        this.password = builder.password;
        this.authMechanism = builder.authMechanism;
        this.localHostname = builder.localHostname;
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
            var transport = new PipelineSmtpTransport(ch);
            this.channel = ch;
            this.transport = transport;

            var handler = new SmtpClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);

            ctx.registerChannel(this, ch, handler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "SMTP connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("SMTP connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core attaches to the transport: the
            // greeting + EHLO (+ optional SASL exchange) park the caller
            // in the ring while the selector thread feeds it — the same
            // startup-handshake shape the pg/mysql/redis branches use.
            // TLS mode is forced NONE: the service branch is plaintext
            // (mid-stream STARTTLS is socket-branch only, R-4 gap).
            var cfg = SmtpClientConfig.builder(host, port)
                    .tlsMode(SmtpClientConfig.TlsMode.NONE)
                    .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    .readTimeout(Duration.ofMillis(readTimeoutMs))
                    .localHostname(localHostname != null ? localHostname : "localhost");
            if (username != null && password != null) {
                cfg.auth(username, password);
            }
            if (authMechanism != null) {
                cfg.authMechanism(authMechanism);
            }
            var connection = new SmtpConnection(transport, cfg.build());
            this.client = new SmtpClient(connection);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "SMTP client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = client;
        if (c != null) {
            try {
                c.close(); // QUIT + the transport close
            } catch (Exception e) {
                LOG.debug("SMTP client disconnect: {}", e.getMessage());
            }
            this.client = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering SMTP client channel", e);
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

    /** The attached protocol core (after connect): the full SmtpClient send surface. */
    public SmtpClient client() { return client; }

    /** The channel transport (after connect), for advanced use. */
    public PipelineSmtpTransport getTransport() { return transport; }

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
            handler = new SmtpClientChannelHandler(this);
        }
        return handler;
    }

    // ---- Builder ----

    public static class Builder {
        private final String host;
        private final int port;
        private String username;
        private String password;
        private String authMechanism;
        private String localHostname;
        private String name = "smtp-client";
        private final List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        public Builder(String h, int p) { this.host = h; this.port = p; }
        /** SASL credentials (absent = no AUTH in the handshake). */
        public Builder auth(String username, String password) {
            this.username = username;
            this.password = password;
            return this;
        }
        /** Preferred SASL mechanism (absent = auto-select from EHLO). */
        public Builder authMechanism(String mechanism) { this.authMechanism = mechanism; return this; }
        /** The local hostname announced in EHLO. */
        public Builder localHostname(String hostname) { this.localHostname = hostname; return this; }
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
        public SmtpClientService build() { return new SmtpClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
