package ssg.legoflow.network.snmp.server.service;

import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.network.snmp.protocol.SnmpCodec;
import ssg.legoflow.network.snmp.protocol.SnmpMessage;
import ssg.legoflow.network.snmp.protocol.VarBind;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.server.MibTree;
import ssg.legoflow.network.snmp.server.SnmpRequestProcessor;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
/**
 * Service-based SNMP agent (DP/DF/service branch, enforce_dpdf Phase 6).
 *
 * <p>The service owns the socket lifecycle: a non-blocking
 * {@link DatagramChannel} wrapped in a {@link UdpDataChannel} is bound and
 * registered with the service channel manager, which drives it with its
 * selector. Each datagram the manager reads is fired as a
 * {@code fireDatagram} event on the service's channel pipeline (WIP.md
 * D-9); {@link SnmpAgentChannelHandler} decodes it, hands the PDU to the
 * transport-agnostic {@link SnmpRequestProcessor} — the same core the
 * direct-socket {@code SnmpAgent} branch drives — and answers the sender
 * over the same channel. Only where the bytes come from differs.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var agent = SnmpAgentService.builder("0.0.0.0", 161)
 *     .mibTree(mib)
 *     .usmEngine(usm)
 *     .build();
 * agent.connect(ctx);
 * int port = agent.port();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class SnmpAgentService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final String bindHost;
    private final int configuredPort;
    private final MibTree mibTree;
    private final UsmEngine usmEngine;

    private volatile UdpDataChannel udpChannel;
    private volatile SnmpRequestProcessor processor;
    private volatile SnmpAgentChannelHandler handler;

    SnmpAgentService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "SNMP Agent Service", builder.priority, builder.dependencies));
        this.bindHost = builder.host;
        this.configuredPort = builder.port;
        this.mibTree = builder.mibTree != null
                ? builder.mibTree : new MibTree();
        this.usmEngine = builder.usmEngine != null
                ? builder.usmEngine
                : new UsmEngine("snmp-engine-id".getBytes(StandardCharsets.UTF_8));
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // 1. The service owns the socket: non-blocking datagram channel.
            var raw = DatagramChannel.open();
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(bindHost, configuredPort));
            this.udpChannel = udp;
            this.processor = new SnmpRequestProcessor(mibTree, usmEngine);

            // 2. Register with the manager; the handler answers each
            //    fireDatagram on the shared pipeline.
            this.handler = new SnmpAgentChannelHandler(this);
            ctx.registerChannel(this, udp, handler);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("SNMP agent service failed to start", e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the port the service is listening on, or -1 before connect. */
    public int port() {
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

    /** Returns the bound address (useful when binding to port 0). */
    public InetSocketAddress boundAddress() {
        var udp = udpChannel;
        if (udp == null) {
            return null;
        }
        try {
            return (InetSocketAddress) udp.getLocalAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns the MIB tree this agent answers against. */
    public MibTree mibTree() {
        return mibTree;
    }

    /** Returns the USM engine whose engineId labels responses. */
    public UsmEngine usmEngine() {
        return usmEngine;
    }

    /** Returns the transport-agnostic request processor (after connect). */
    public SnmpRequestProcessor getProcessor() {
        var p = processor;
        if (p == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        return p;
    }

    /** Delegates to the shared core's statistics. */
    public long queriesProcessed() {
        var p = processor;
        return p != null ? p.requestsProcessed() : 0;
    }

    /** Delegates to the shared core's statistics. */
    public long responsesBuilt() {
        var p = processor;
        return p != null ? p.responsesBuilt() : 0;
    }

    /** Delegates to the shared core's statistics. */
    public long notificationsBuilt() {
        var p = processor;
        return p != null ? p.notificationsBuilt() : 0;
    }

    /**
     * Sends a TrapV2 notification to the specified target over the
     * manager-driven channel.
     *
     * @param targetHost the target hostname or IP
     * @param targetPort the target port (typically 162)
     * @param sysUpTime  the sysUpTime value in hundredths of a second
     * @param trapOid    the trap OID
     * @param varBinds   additional variable bindings
     * @throws IOException if sending fails or connect() has not been called
     */
    public void sendTrapV2(String targetHost, int targetPort, long sysUpTime,
                           ObjectIdentifier trapOid, VarBind... varBinds)
            throws IOException {
        var udp = udpChannel;
        if (udp == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        SnmpMessage msg = getProcessor().buildTrapV2(sysUpTime, trapOid, varBinds);
        udp.sendTo(ByteBuffer.wrap(SnmpCodec.encodeMessage(msg)),
                new InetSocketAddress(InetAddress.getByName(targetHost), targetPort));
    }

    /**
     * Sends an InformRequest notification to the specified target over the
     * manager-driven channel.
     *
     * @param targetHost the target hostname or IP
     * @param targetPort the target port
     * @param sysUpTime  the sysUpTime value
     * @param trapOid    the inform OID
     * @param varBinds   additional variable bindings
     * @throws IOException if sending fails or connect() has not been called
     */
    public void sendInform(String targetHost, int targetPort, long sysUpTime,
                           ObjectIdentifier trapOid, VarBind... varBinds)
            throws IOException {
        var udp = udpChannel;
        if (udp == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        SnmpMessage msg = getProcessor().buildInform(sysUpTime, trapOid, varBinds);
        udp.sendTo(ByteBuffer.wrap(SnmpCodec.encodeMessage(msg)),
                new InetSocketAddress(InetAddress.getByName(targetHost), targetPort));
    }

    /** Returns the channel handler (after connect). */
    public ChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the handler is wired during connect");
        }
        return h;
    }

    @Override
    protected ByteBuffer[] convertToOutput(ssg.legoflow.blocks.Context ctx, ByteBuffer... input) {
        // Datagram traffic flows through the pipeline's fireDatagram events,
        // not the DP/DF consume path.
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(ssg.legoflow.blocks.Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "snmp-agent";
        private java.util.List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private MibTree mibTree;
        private UsmEngine usmEngine;

        public Builder(String host, int port) {
            this.host = host;
            this.port = port;
        }

        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            java.util.List<String> list = new java.util.ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public Builder mibTree(MibTree tree) { this.mibTree = tree; return this; }
        public Builder usmEngine(UsmEngine engine) { this.usmEngine = engine; return this; }
        public SnmpAgentService build() { return new SnmpAgentService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
