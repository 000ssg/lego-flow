package ssg.legoflow.upnp.ssdp.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.MulticastConfig;
import ssg.legoflow.service.channel.MulticastDataChannel;
import ssg.legoflow.upnp.ssdp.SsdpChannelHandler;
import ssg.legoflow.upnp.ssdp.SsdpConstants;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Service-based SSDP endpoint (DP/DF/service branch, enforce_dpdf Phase 15).
 *
 * <p>The service owns the socket lifecycle: a non-blocking datagram channel
 * wrapped in a {@link MulticastDataChannel} is bound to the FIXED SSDP port
 * (239.255.255.250:1900 — there is no port-0 option in SSDP), joins the
 * group on the configured interface (TTL from the builder, loopback
 * enabled — local discovery depends on it), and is registered with the
 * channel manager, which drives all receives. Outgoing datagrams leave
 * through the core's {@code SsdpDatagramSink} seam, wired in
 * {@code doConnect} to the manager-driven channel
 * ({@code UdpDataChannel::sendTo}).
 *
 * <p>The shared core is the unstarted managed {@link SsdpService}
 * ({@link SsdpService#forManagedChannel}) — available from build time, so
 * device identities can be registered through {@link #core()} before
 * {@code connect()}. Datagram arrival is fed to the branch-agnostic
 * {@link SsdpChannelHandler} pipeline handler, which parses and hands the
 * message to {@link SsdpService#processMessage} — the same code the socket
 * branch runs (WIP.md D-32: one core, two datagram paths).
 *
 * <p>{@code SO_REUSEADDR} (from the service-module
 * {@link MulticastDataChannel#openMulticastChannel}) plus {@code SO_REUSEPORT}
 * (set here where supported — the helper does not) allow two or more
 * services per host, matching the socket branch's two-services-per-host
 * contract. The Windows JDK does not expose {@code SO_REUSEPORT}
 * (UnsupportedOperationException on setOption): a single service still
 * binds with SO_REUSEADDR alone, a second co-located service gets a
 * BindException (the L3 E2E suites gate on the option's support).
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var ssdp = SsdpServiceService.builder(iface)
 *     .multicastTtl(4)
 *     .build();
 * ssdp.core().registerDevice(new SsdpService.DeviceIdentity(
 *         "http://host:80/desc.xml", "upnp:rootdevice",
 *         "uuid:abc::upnp:rootdevice", "LegoFlow/0.2", 1800));
 * services.register(ssdp);
 * ssdp.connect(ctx);
 * }</pre>
 *
 * <p>The strict state machine applies: a second {@code disconnect()} is an
 * invalid STOPPED → STOPPED transition ({@code StateTransitionException}) —
 * the same contract the CoAP/SMTP/IMAP service branches share.
 *
 * @since 0.2.0
 */
public final class SsdpServiceService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final NetworkInterface networkInterface;
    private final int multicastTtl;
    private final SsdpService core;

    private volatile MulticastDataChannel multicastChannel;
    private volatile SsdpChannelHandler handler;

    SsdpServiceService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "SSDP Service",
                        builder.priority, builder.dependencies));
        this.networkInterface = Objects.requireNonNull(builder.networkInterface,
                "networkInterface must not be null");
        this.multicastTtl = builder.multicastTtl;
        // The unstarted managed core — the service wires its sink in
        // doConnect (the channel does not exist until then).
        this.core = SsdpService.forManagedChannel(this.networkInterface, this.multicastTtl);
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // The service owns the socket: non-blocking datagram channel
            // driven by the channel manager's selector. The service-module
            // helper sets only SO_REUSEADDR — SSDP's fixed port needs
            // SO_REUSEPORT for two or more services per host, where the
            // platform supports the option (the Windows JDK does not — a
            // single service still binds with SO_REUSEADDR alone).
            var raw = MulticastDataChannel.openMulticastChannel(StandardProtocolFamily.INET);
            try {
                raw.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            } catch (UnsupportedOperationException unsupported) {
                // SO_REUSEPORT unavailable (e.g. the Windows JDK) — SO_REUSEADDR only.
            }
            var mdc = new MulticastDataChannel(raw);
            mdc.bind(new InetSocketAddress(SsdpConstants.MULTICAST_PORT));
            mdc.joinGroup(new MulticastConfig(
                    networkInterface,
                    SsdpConstants.getMulticastAddress(),
                    multicastTtl,
                    true)); // loopback ON — local E2E depends on it
            this.multicastChannel = mdc;

            // The branch seam: M-SEARCH/NOTIFY and search responses leave
            // through the manager-driven channel.
            core.setSendSink(mdc::sendTo);
            core.startMaintenance();

            this.handler = new SsdpChannelHandler(core);
            ctx.registerChannel(this, mdc, handler);
        } catch (IOException e) {
            throw new RuntimeException(
                    "SSDP service failed to bind multicast port " + SsdpConstants.MULTICAST_PORT, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null && multicastChannel != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            // close() drops the group membership, then closes the channel.
            if (multicastChannel != null) multicastChannel.close();
        } catch (Exception ignored) {}
        try {
            // The branch-neutral teardown: stops the maintenance scheduler
            // and clears the core's device cache and identities (the socket
            // branch's close() runs the same half plus the channel close).
            core.close();
        } catch (Exception ignored) {}
        multicastChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /**
     * Returns the bound port (the fixed SSDP multicast port after connect),
     * or -1 before connect.
     *
     * @since 0.2.0
     */
    public int localPort() {
        var mdc = multicastChannel;
        if (mdc == null) {
            return -1;
        }
        try {
            var addr = mdc.getLocalAddress();
            return addr instanceof InetSocketAddress isa ? isa.getPort() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Returns the shared protocol core (from build time — register device
     * identities before connect; they are advertised in NOTIFY and answered
     * for in M-SEARCH responses).
     *
     * @since 0.2.0
     */
    public SsdpService core() {
        return core;
    }

    /**
     * Returns the channel handler for the manager pipeline (after connect).
     * Before {@code connect()} the handler is not yet wired.
     *
     * @since 0.2.0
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

    /**
     * Builder for {@link SsdpServiceService} instances.
     *
     * @since 0.2.0
     */
    public static class Builder {
        private final NetworkInterface networkInterface;
        private int multicastTtl = SsdpService.DEFAULT_MULTICAST_TTL;
        private String name = "ssdp-service";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(NetworkInterface networkInterface) {
            this.networkInterface = networkInterface;
        }

        /** The multicast Time-To-Live (1-255); default 4 (UDA). */
        public Builder multicastTtl(int ttl) {
            if (ttl < 1 || ttl > 255) {
                throw new IllegalArgumentException("multicastTtl must be between 1 and 255: " + ttl);
            }
            this.multicastTtl = ttl;
            return this;
        }

        public Builder name(String n) { this.name = n; return this; }

        public Builder dependencies(String... d) {
            var list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) { this.priority = p; return this; }

        public SsdpServiceService build() { return new SsdpServiceService(this); }
    }

    /**
     * Creates a builder bound to the given network interface.
     *
     * @param networkInterface the interface for multicast communication
     * @since 0.2.0
     */
    public static Builder builder(NetworkInterface networkInterface) {
        return new Builder(networkInterface);
    }
}
