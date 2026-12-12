package ssg.legoflow.network.syslog.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.SslByteFilter;
import ssg.legoflow.service.channel.SslPipelineByteTransport;
import ssg.legoflow.service.channel.UdpDataChannel;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.ServerSocketChannel;
import java.net.StandardSocketOptions;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Service-based syslog collector (DP/DF/service branch, enforce_dpdf
 * Phase 3.4). The service owns the listening sockets, driven by the
 * channel manager's selector — no virtual-thread accept loops of its own.
 *
 * <ul>
 *   <li><b>TCP</b> (RFC 6587) — bound, non-blocking
 *       {@code ServerSocketChannel} wrapped in a {@link ServerDataChannel};
 *       the manager accepts each client and drives it on the same
 *       selector. Per-connection framing runs through the shared
 *       {@link ssg.legoflow.network.syslog.transport.SyslogFrameDecoder}
 *       (auto-detecting octet counting vs non-transparent) — the same
 *       state machine the socket-branch {@code TcpCollector} feeds;
 *       only the byte source differs.</li>
 *   <li><b>UDP</b> (RFC 5426) — bound {@link UdpDataChannel}; each
 *       datagram is one unframed message. The channel family is matched
 *       to the resolved bind address (a dual-stack wildcard socket loses
 *       single-stack loopback datagrams on JDK 25 / Darwin 25.6 —
 *       WIP.md D-13b); the default bind is IPv4 {@code 0.0.0.0}.</li>
 *   <li><b>TLS</b> (RFC 5425, TCP only) — a {@code Builder.ssl(SSLContext)}
 *       gives every accepted client its own {@link SslPipelineByteTransport}
 *       (one shared {@link SslByteFilter} per connection, enforce_dpdf
 *       R-4): the selector read events feed the filter, the plaintext
 *       comes back out through the ring and the shared frame decoder.
 *       Non-TLS clients on a non-TLS collector keep the direct path —
 *       the filter only exists when the builder asked for it.</li>
 * </ul>
 *
 * <p>Delivery threads: TCP messages are delivered on the selector
 * thread, UDP messages on the manager's processing pool — keep the
 * handler short (or dispatch off).
 *
 * @since 0.1.0
 */
public final class SyslogCollectorService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(SyslogCollectorService.class);

    private final int port;
    private final InetSocketAddress bindAddress;
    private final TransportMode mode;
    /** TLS (RFC 5425) on the TCP branch; null for plain TCP. */
    private final SSLContext sslContext;

    private volatile Consumer<SyslogMessage> messageHandler;
    private volatile ServerDataChannel serverChannel;
    private volatile UdpDataChannel udpChannel;
    /** Accepted TCP client channels — closed on teardown. */
    private final Set<DataChannel> clients = ConcurrentHashMap.newKeySet();

    /** Transport mode for the syslog collector. */
    public enum TransportMode { UDP, TCP }

    private SyslogCollectorChannelHandler tcpHandler;
    private InboundDatagramHandler udpHandler;

    SyslogCollectorService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "Syslog Collector Service",
                        builder.priority, builder.dependencies));
        this.port = builder.port;
        this.bindAddress = builder.bindAddress;
        this.mode = builder.mode;
        this.sslContext = builder.sslContext;
    }

    /** TLS context (for the channel handler); null when plain TCP. */
    SSLContext sslContext() {
        return sslContext;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            if (mode == TransportMode.TCP) {
                var ssc = ServerSocketChannel.open();
                ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                ssc.bind(new InetSocketAddress(port));
                ssc.configureBlocking(false);
                var server = new ServerDataChannel(ssc);
                this.serverChannel = server;
                ctx.registerServerChannel(this, server);
                // The manager's accept path fires the service pipeline's
                // handlers per accepted client (onConnect/onRead/...).
                this.tcpHandler = new SyslogCollectorChannelHandler(this);
                ctx.getChannelManager().getChannelPipeline(this).addLast(tcpHandler);
            } else {
                var bind = bindAddress != null ? bindAddress
                        : new InetSocketAddress("0.0.0.0", port);
                // Family matched to the resolved bind address (WIP.md D-13b).
                var raw = DatagramChannel.open(
                        bind.getAddress() instanceof Inet6Address
                                ? StandardProtocolFamily.INET6
                                : StandardProtocolFamily.INET);
                raw.configureBlocking(false);
                var udp = new UdpDataChannel(raw);
                udp.bind(bind);
                this.udpChannel = udp;
                this.udpHandler = new InboundDatagramHandler();
                ctx.registerChannel(this, udp, udpHandler);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Syslog collector failed to bind: " + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                if (serverChannel != null) {
                    mgr.unregisterServerChannel(this);
                }
                if (udpChannel != null) {
                    mgr.unregisterChannel(this);
                }
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering syslog collector channels", e);
        }
        // Accepted clients are not in the manager's per-service maps —
        // close them here so their keys cancel.
        for (var client : clients) {
            try { client.close(); } catch (IOException ignored) {}
        }
        clients.clear();
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {}
        try {
            if (udpChannel != null) udpChannel.close();
        } catch (IOException ignored) {}
        serverChannel = null;
        udpChannel = null;
        tcpHandler = null;
        udpHandler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Registers the message delivery handler. */
    public void setHandler(Consumer<SyslogMessage> handler) {
        this.messageHandler = handler;
    }

    /** Delivers a decoded message (called from the channel handlers). */
    void deliver(SyslogMessage message) {
        var h = messageHandler;
        if (h == null) {
            LOG.debug("No syslog collector handler registered — message dropped");
            return;
        }
        try {
            h.accept(message);
        } catch (Exception e) {
            LOG.warn("Syslog collector handler failed", e);
        }
    }

    /** The local port this collector is bound to (after connect). */
    public int localPort() throws IOException {
        if (mode == TransportMode.TCP) {
            var server = serverChannel;
            if (server == null) throw new IllegalStateException("Collector not connected");
            return ((InetSocketAddress) server.getServerSocketChannel().getLocalAddress()).getPort();
        }
        var udp = udpChannel;
        if (udp == null) throw new IllegalStateException("Collector not connected");
        return ((InetSocketAddress) udp.getLocalAddress()).getPort();
    }

    /** Accepted TCP client channels (after connect); empty for UDP. */
    public Set<DataChannel> clients() {
        return Set.copyOf(clients);
    }

    void trackClient(DataChannel channel) { clients.add(channel); }
    void untrackClient(DataChannel channel) { clients.remove(channel); }

    public ChannelHandler createChannelHandler() {
        return new SyslogCollectorChannelHandler(this);
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // Collector: network data flows through the channel handlers, not
        // consume(); an input buffer is treated as an already-encoded
        // message for DP/DF composition.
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

    private void processInbound(ByteBuffer data) {
        var out = new byte[data.remaining()];
        data.duplicate().get(out);
        String text = new String(out, StandardCharsets.UTF_8);
        deliver(SyslogCodec.decode(text));
    }

    /** Fire-and-forget collector: inbound datagrams are the protocol. */
    private final class InboundDatagramHandler implements DatagramHandler {
        @Override
        public void onDatagram(DataChannel ch, DatagramPacketInfo packet) {
            if (packet == null) return;
            String text = new String(packet.toByteArray(), StandardCharsets.UTF_8);
            try {
                deliver(SyslogCodec.decode(text));
            } catch (Exception e) {
                // Bad message, nothing to disconnect (datagram semantics).
                LOG.warn("Error parsing syslog datagram: {}", text, e);
            }
        }

        @Override
        public void onSendComplete(DataChannel channel, java.net.SocketAddress target) {
            // A collector does not send.
        }
    }

    public static class Builder {
        private final int port;
        private InetSocketAddress bindAddress;
        private TransportMode mode = TransportMode.TCP;
        private SSLContext sslContext;
        private String name = "syslog-collector";
        private List<String> dependencies = List.of();
        private int priority = 100;

        public Builder(int port) { this.port = port; }
        /** Bind address; defaults to wildcard for the port (IPv4 in UDP mode). */
        public Builder bindAddress(InetSocketAddress address) { this.bindAddress = address; return this; }
        public Builder mode(TransportMode m) { this.mode = m; return this; }
        /**
         * TLS (RFC 5425) over the TCP branch: every accepted client
         * gets its own {@code SslByteFilter} (enforce_dpdf R-4); the
         * plaintext ring feeds the shared frame decoder. Ignored in UDP
         * mode.
         */
        public Builder ssl(SSLContext context) { this.sslContext = context; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public SyslogCollectorService build() { return new SyslogCollectorService(this); }
    }

    public static Builder builder(int port) { return new Builder(port); }
}
