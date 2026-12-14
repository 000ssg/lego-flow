package ssg.legoflow.network.syslog.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.network.syslog.transport.FramingMode;
import ssg.legoflow.network.syslog.transport.SyslogFraming;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.SslByteFilter;
import ssg.legoflow.service.channel.SslPipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
/**
 * Service-based syslog sender (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle, driven by the channel
 * manager's selector:
 * <ul>
 *   <li><b>TCP</b> — non-blocking {@code SocketChannel} →
 *       {@link TcpDataChannel} → {@link PipelineByteTransport}. Sends are
 *       enqueue-only: the selector thread performs the actual write
 *       (non-blocking, re-queueing on backpressure) — a stalled collector
 *       cannot pin the caller, which on this platform (JDK 25 / Darwin
 *       25.6) the socket branch cannot guarantee on the write path
 *       (WIP.md D-13c). Teardown drains the queue before close (WIP.md
 *       D-12) so a one-shot sender never loses its last message.</li>
 *   <li><b>UDP</b> — bound {@link UdpDataChannel} (RFC 5426, one
 *       datagram per message, unframed), channel family matched to the
 *       resolved target (WIP.md D-13b).</li>
 *   <li><b>TLS</b> (RFC 5425, TCP only) — a {@code Builder.ssl(SSLContext)}
 *       swaps the pipeline for a {@link SslPipelineByteTransport}: the
 *       shared TLS data filter ({@link SslByteFilter}, enforce_dpdf R-4)
 *       wraps at the send edge and unwraps at the read edge, the
 *       handshake is driven by the same selector read/write events, and
 *       the connect gates on {@code flushHandshake(30s)} so a peer that
 *       never completes the handshake fails the connect instead of
 *       hanging it.</li>
 * </ul>
 *
 * <p>Both branches frame through the shared {@link SyslogFraming} helper
 * (the socket-branch {@code TcpSender} does the same — only where the
 * bytes come from differs).
 *
 * @since 0.1.0
 */
public final class SyslogSenderService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(SyslogSenderService.class);

    private static final long CONNECT_WAIT_MS = 5000;
    /**
     * TLS handshake-completion budget. 30 s per the D-31/D-33
     * load-tolerance policy: the budget is a HANG DETECTOR, not a rate
     * limiter — a healthy loopback handshake is sub-second, but the
     * whole-JVM stall regime that broke the 5 s budgets elsewhere
     * (this test class's 5 s latch flaked in run 129734488109; the
     * class backstop @Timeout(120) still bounds a genuinely hung
     * handshake).
     */
    private static final long HANDSHAKE_WAIT_MS = 30_000;
    /**
     * Drain budget for a one-shot teardown right after the last send
     * (D-12). 30 s: a timeout here DISCARDS queued bytes (a silently
     * short transfer), so it must outlast the same stall regime — the
     * D-36 ftp flush budget got the same treatment.
     */
    private static final Duration FLUSH_TIMEOUT = Duration.ofSeconds(30);

    private final String host;
    private final int port;
    private volatile Consumer<SyslogSendResult> sendCallback;

    /** Transport mode for syslog sending. */
    public enum TransportMode { UDP, TCP }

    private final TransportMode mode;
    private final FramingMode framingMode;
    /** TLS (RFC 5425) on the TCP branch; null for plain TCP. */
    private final SSLContext sslContext;

    private volatile TcpDataChannel tcpChannel;
    private volatile PipelineByteTransport pipeline;
    private volatile UdpDataChannel udpChannel;
    private volatile InetSocketAddress target;

    /** Result of a send attempt. */
    public record SyslogSendResult(boolean success, String message) {
        public static SyslogSendResult ok(String msg) { return new SyslogSendResult(true, msg); }
        public static SyslogSendResult error(String msg) { return new SyslogSendResult(false, msg); }
    }

    SyslogSenderService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "Syslog Sender Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.mode = builder.mode;
        this.framingMode = builder.framingMode;
        this.sslContext = builder.sslContext;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            if (mode == TransportMode.UDP) {
                this.target = new InetSocketAddress(host, port);
                // Family matched to the resolved target: a dual-stack
                // wildcard socket carrying single-stack traffic loses
                // datagrams on JDK 25 / Darwin 25.6 (WIP.md D-13b).
                var raw = DatagramChannel.open(
                        target.getAddress() instanceof Inet6Address
                                ? StandardProtocolFamily.INET6
                                : StandardProtocolFamily.INET);
                var udp = new UdpDataChannel(raw);
                udp.bind(new InetSocketAddress(0)); // wildcard, ephemeral port
                this.udpChannel = udp;
                ctx.registerChannel(this, udp, new NoInboundDatagramHandler());
            } else {
                var socketChannel = SocketChannel.open();
                socketChannel.configureBlocking(false);
                var dataChannel = new TcpDataChannel(socketChannel);
                PipelineByteTransport pipeline;
                if (sslContext != null) {
                    // TLS (RFC 5425): the shared TLS data filter (R-4)
                    // layered on the byte pipeline — plaintext ring,
                    // ciphertext at the socket edge.
                    var filter = new SslByteFilter(
                            sslContext.createSSLEngine(host, port), true);
                    var tls = new SslPipelineByteTransport(dataChannel, filter);
                    pipeline = tls;
                    // Client hello — queue it before the send gate opens
                    // (send() throws pre-handshake by contract).
                    for (var buf : filter.drainWrap()) {
                        tls.sendHandshakeOutput(buf);
                    }
                } else {
                    pipeline = new PipelineByteTransport(dataChannel);
                }
                this.pipeline = pipeline;
                this.tcpChannel = dataChannel;

                var handler = new SyslogSenderChannelHandler(this);
                var latch = new CountDownLatch(1);
                handler.setConnectLatch(latch);
                ctx.registerChannel(this, dataChannel, handler);

                // Async TCP connect, bounded wait — a refused/unreachable
                // peer fails the connect instead of hanging the caller.
                socketChannel.connect(new InetSocketAddress(host, port));
                if (!latch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    if (pipeline.isOpen()) pipeline.close();
                    throw new RuntimeException(
                            "syslog connect timeout after " + CONNECT_WAIT_MS + " ms: " + host + ":" + port);
                }
                var error = handler.takeConnectError();
                if (error != null) {
                    if (pipeline.isOpen()) pipeline.close();
                    throw new RuntimeException(
                            "syslog connect failed: " + host + ":" + port, error);
                }
                if (pipeline instanceof SslPipelineByteTransport tls) {
                    // Handshake must complete over the wire — a peer that
                    // connects but never finishes (wrong protocol, MITM)
                    // fails the connect instead of hanging the caller.
                    if (!tls.flushHandshake(HANDSHAKE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        tls.close();
                        var f = tls.filter().failure();
                        throw new RuntimeException(
                                "syslog TLS handshake failed: " + host + ":" + port, f);
                    }
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Syslog sender failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var p = pipeline;
        if (p != null) {
            // D-12: drain before close — send() is enqueue-only, and
            // close() clears the queue; a one-shot sender that closes
            // right after its last send must flush first or the message
            // is silently discarded.
            if (!p.flush(FLUSH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("Syslog sender queue not fully drained before close — "
                        + "the collector may have vanished; last messages discarded");
            }
            p.close();
        }
        var udp = udpChannel;
        if (udp != null) {
            try { udp.close(); } catch (IOException ignored) {}
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        pipeline = null;
        tcpChannel = null;
        udpChannel = null;
        transitionTo(ProcessorState.STOPPED);
    }

    public void setSendCallback(Consumer<SyslogSendResult> cb) { this.sendCallback = cb; }

    /** Returns the TCP pipeline transport (after a TCP connect), for advanced use. */
    public PipelineByteTransport getPipeline() { return pipeline; }

    /**
     * Sends a syslog message through the branch transport.
     *
     * @param message the message to send
     * @throws IllegalStateException if the service is not connected
     * @throws IOException if the UDP hand to the kernel fails
     */
    public void send(SyslogMessage message) throws IOException {
        sendBytes(SyslogCodec.encodeToBytes(message));
    }

    /**
     * Sends pre-encoded message bytes. TCP: enqueue on the pipeline (the
     * selector writes, re-queueing on backpressure — never pins the
     * caller). UDP: one unframed datagram to the target.
     *
     * @param data the encoded message bytes
     * @throws IllegalStateException if the service is not connected
     * @throws IOException if the UDP hand to the kernel fails
     */
    public void sendBytes(byte[] data) throws IOException {
        if (mode == TransportMode.UDP) {
            var udp = udpChannel;
            if (udp == null || target == null) {
                throw new IllegalStateException("Syslog sender not connected");
            }
            udp.sendTo(ByteBuffer.wrap(data), target);
            notifySend("datagram queued");
        } else {
            var p = pipeline;
            if (p == null) {
                throw new IllegalStateException("Syslog sender not connected");
            }
            p.send(ByteBuffer.wrap(SyslogFraming.frame(data, framingMode)));
            notifySend("message queued");
        }
    }

    private void notifySend(String detail) {
        var cb = sendCallback;
        if (cb != null) {
            try {
                cb.accept(SyslogSendResult.ok(detail));
            } catch (Exception e) {
                LOG.debug("Send callback failed", e);
            }
        }
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        for (ByteBuffer buf : input) {
            try {
                if (buf != null && buf.hasRemaining()) processInbound(buf);
            } catch (Exception e) {
                ctx.handleError(e);
            }
        }
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    /** DP/DF path: an input buffer is pre-encoded message bytes to send. */
    private void processInbound(ByteBuffer data) throws IOException {
        var out = new byte[data.remaining()];
        data.duplicate().get(out);
        sendBytes(out);
    }

    public ChannelHandler createChannelHandler() { return new SyslogSenderChannelHandler(this); }

    /** Fire-and-forget sender: inbound datagrams are not expected. */
    private final class NoInboundDatagramHandler implements DatagramHandler {
        @Override
        public void onDatagram(DataChannel ch, DatagramPacketInfo packet) {
            LOG.debug("Unexpected inbound syslog datagram: {} bytes from {}",
                    packet == null ? -1 : packet.size(),
                    packet == null ? null : packet.sender());
        }

        @Override
        public void onSendComplete(DataChannel channel, java.net.SocketAddress target) {
            // Fire-and-forget (RFC 5426): delivery is the kernel's problem.
        }
    }

    public static class Builder {
        private final String host;
        private final int port;
        private TransportMode mode = TransportMode.TCP;
        private FramingMode framingMode = FramingMode.OCTET_COUNTING;
        private SSLContext sslContext;
        private String name = "syslog-sender";
        private List<String> dependencies = List.of();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        public Builder mode(TransportMode m) { this.mode = m; return this; }
        /** TCP framing mode (RFC 6587); ignored in UDP mode (unframed). */
        public Builder framingMode(FramingMode f) { this.framingMode = f; return this; }
        /**
         * TLS (RFC 5425) over the TCP branch: one shared
         * {@code SslByteFilter} per connection (enforce_dpdf R-4); the
         * ring holds plaintext, the socket carries ciphertext. Ignored
         * in UDP mode.
         */
        public Builder ssl(SSLContext context) { this.sslContext = context; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public SyslogSenderService build() { return new SyslogSenderService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
