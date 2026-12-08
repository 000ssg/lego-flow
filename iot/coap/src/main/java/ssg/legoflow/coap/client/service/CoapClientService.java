package ssg.legoflow.coap.client.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.coap.client.CoapClient;
import ssg.legoflow.coap.client.CoapClientConfig;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Service-based CoAP client (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking
 * {@link DatagramChannel} — family-matched to the resolved target
 * (WIP.md D-13b: a dual-stack wildcard socket carrying single-stack
 * loopback traffic loses response datagrams on JDK 25 / Darwin 25.6) —
 * wrapped in a {@link UdpDataChannel} and registered with the channel
 * manager is driven by its selector. The shared protocol core
 * {@link CoapClient} attaches in {@code doConnect}: request datagrams go
 * out through {@code UdpDataChannel::sendTo} (the {@code CoapDatagramSink}
 * seam) and response datagrams come back through the handler's
 * {@code onDatagram} dispatch into {@link CoapClient#onDatagram(ByteBuffer)}.
 * Retransmission, response correlation, and observe dispatch are the same
 * code the socket branch runs — only where the datagrams come from and go
 * differs (WIP.md D-14: never re-introduce a protocol-core fork per
 * branch).
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var coap = CoapClientService.builder("localhost", port)
 *     .ackTimeout(2000)
 *     .build();
 * services.register(coap);
 * coap.connect(ctx);
 * CoapResponse response = coap.client().get("/time");
 * }</pre>
 *
 * @since 0.3.0
 */
public final class CoapClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final String host;
    private final int port;
    private final long ackTimeoutMs;
    private final int maxRetransmit;
    private final int preferredBlockSize;

    private volatile UdpDataChannel udpChannel;
    private volatile CoapClient client;
    private volatile CoapClientChannelHandler handler;

    CoapClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "CoAP Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.ackTimeoutMs = builder.ackTimeoutMs;
        this.maxRetransmit = builder.maxRetransmit;
        this.preferredBlockSize = builder.preferredBlockSize;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // The service owns the socket: non-blocking datagram channel,
            // driven by the channel manager's selector. Family matched to
            // the resolved target (WIP.md D-13b).
            var server = new InetSocketAddress(host, port);
            var raw = DatagramChannel.open(
                    server.getAddress() instanceof Inet6Address
                            ? StandardProtocolFamily.INET6
                            : StandardProtocolFamily.INET);
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(0)); // wildcard, ephemeral port
            this.udpChannel = udp;

            // The shared core attaches with the channel as its datagram
            // sink — no self-owned channel in this branch.
            var config = new CoapClientConfig(host, port, ackTimeoutMs, maxRetransmit, preferredBlockSize);
            this.client = new CoapClient(config, udp::sendTo);

            this.handler = new CoapClientChannelHandler(this);
            ctx.registerChannel(this, udp, handler);
        } catch (IOException e) {
            throw new RuntimeException("CoAP client service failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            if (client != null) {
                // Cancels in-flight requests — a parked future would
                // otherwise wait out the full retransmit budget.
                client.close();
            }
        } catch (Exception ignored) {}
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null && udpChannel != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (udpChannel != null) udpChannel.close();
        } catch (Exception ignored) {}
        client = null;
        udpChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the shared protocol core (after connect). */
    public CoapClient client() {
        var c = client;
        if (c == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        return c;
    }

    /** Returns the manager-driven datagram channel (after connect). */
    public UdpDataChannel getUdpChannel() {
        return udpChannel;
    }

    /**
     * Returns the channel handler for the manager pipeline (after connect).
     * Before {@code connect()} the handler is not yet wired.
     */
    public ChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the channel handler is wired during connect");
        }
        return h;
    }

    /** Called by the channel handler when a datagram arrives. */
    void onDatagram(ByteBuffer data) {
        var c = client;
        if (c != null) {
            c.onDatagram(data);
        }
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "coap-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        /** RFC 7252 default ACK timeout. */
        private long ackTimeoutMs = 2000;
        /** RFC 7252 default maximum retransmissions. */
        private int maxRetransmit = 4;
        private int preferredBlockSize = 512;

        public Builder(String host, int port) {
            this.host = host;
            this.port = port;
        }

        public Builder name(String n) { this.name = n; return this; }

        /** CON ACK timeout in milliseconds (default 2000). */
        public Builder ackTimeout(long ms) { this.ackTimeoutMs = ms; return this; }

        /** Maximum CON retransmissions (default 4). */
        public Builder maxRetransmit(int n) { this.maxRetransmit = n; return this; }

        public Builder dependencies(String... d) {
            var list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public CoapClientService build() { return new CoapClientService(this); }
    }

    public static Builder builder(String host, int port) {
        return new Builder(host, port);
    }
}
