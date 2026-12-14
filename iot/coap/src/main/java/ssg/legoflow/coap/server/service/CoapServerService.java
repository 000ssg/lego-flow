package ssg.legoflow.coap.server.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.coap.server.CoapServer;
import ssg.legoflow.coap.server.CoapServerConfig;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Service-based CoAP server (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking bound
 * {@link DatagramChannel} wrapped in a {@link UdpDataChannel} is registered
 * with the channel manager and driven by its selector — the service branch
 * has NO self-owned acceptor. Incoming datagrams are fed to the
 * branch-agnostic core {@link CoapServer#handleMessage(ssg.legoflow.coap.protocol.CoapMessage,
 * java.net.SocketAddress)} by the handler, and replies, observe
 * notifications, and separate responses return through the core's sink —
 * wired in {@code doConnect} to the manager-driven channel
 * ({@code UdpDataChannel::sendTo}). The protocol logic is the same code the
 * socket branch runs — only where the datagrams come from and go differs
 * (WIP.md D-14: never re-introduce a protocol-core fork per branch).
 *
 * <p>The shared core is the unstarted {@link CoapServer} — available from
 * build time, so resources can be registered through {@link #server()}
 * before {@code connect()}.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var coap = CoapServerService.builder(0)
 *     .build();
 * coap.server().add(new MyResource("/time"));
 * services.register(coap);
 * coap.connect(ctx);
 * int port = coap.localPort();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class CoapServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final CoapServerConfig config;
    private final CoapServer server;

    private volatile UdpDataChannel udpChannel;
    private volatile CoapServerChannelHandler handler;

    CoapServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "CoAP Server Service",
                        builder.priority, builder.dependencies));
        this.config = builder.config != null ? builder.config : CoapServerConfig.withPort(builder.port);
        // The unstarted shared core — the service wires its sink in
        // doConnect (the channel does not exist until then).
        this.server = new CoapServer(this.config);
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // The service owns the socket: non-blocking bound UDP channel,
            // driven by the channel manager's selector.
            var raw = DatagramChannel.open();
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(config.port()));
            this.udpChannel = udp;

            // The branch seam: replies/notifications/separate responses
            // leave through the manager-driven channel.
            server.setResponseSink(udp::sendTo);
            server.startDedupMaintenance();

            this.handler = new CoapServerChannelHandler(this);
            ctx.registerChannel(this, udp, handler);
        } catch (IOException e) {
            throw new RuntimeException("CoAP server service failed to start on port " + config.port(), e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null && udpChannel != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (udpChannel != null) udpChannel.close();
        } catch (Exception ignored) {}
        try {
            // The branch-neutral teardown: stops the dedup maintenance and
            // clears the core's state maps (the socket branch's stop() runs
            // the same half plus the channel close).
            server.shutdown();
        } catch (Exception ignored) {}
        udpChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the bound port, or -1 before connect. */
    public int localPort() {
        var udp = udpChannel;
        if (udp == null) {
            return -1;
        }
        try {
            var addr = udp.getLocalAddress();
            return addr instanceof InetSocketAddress isa ? isa.getPort() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Returns the shared protocol core (from build time — add resources
     * before connect).
     */
    public CoapServer server() {
        return server;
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

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final int port;
        private CoapServerConfig config;
        private String name = "coap-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(int port) {
            this.port = port;
        }

        /** Full server configuration (overrides the port). */
        public Builder config(CoapServerConfig c) { this.config = c; return this; }

        public Builder name(String n) { this.name = n; return this; }

        public Builder dependencies(String... d) {
            var list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public CoapServerService build() { return new CoapServerService(this); }
    }

    public static Builder builder(int port) {
        return new Builder(port);
    }
}
