package ssg.legoflow.network.snmp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.client.SnmpMessageExchange;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.network.snmp.security.UsmUser;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
/**
 * Service-based SNMP manager (DP/DF/service branch, enforce_dpdf Phase 6).
 *
 * <p>The service owns the socket lifecycle: a non-blocking
 * {@link DatagramChannel} wrapped in a {@link UdpDataChannel} is bound
 * (wildcard, ephemeral) and registered with the service channel manager,
 * which drives it with its selector. Requests go out via
 * {@code sendTo}; responses arrive as {@code fireDatagram} events on the
 * service's channel pipeline and are matched to the in-flight request by
 * message ID (RFC 3419 — a stray datagram is never accepted as the
 * answer). An optional trap/inform listener rides a second datagram
 * channel on the manager's auxiliary slot (it shares the service's
 * pipeline; the handler routes by channel identity).
 *
 * <p>The request envelope and response validation come from the shared
 * transport-agnostic core {@link SnmpMessageExchange} — the same code the
 * direct-socket {@code SnmpManager} branch uses; only the datagram I/O
 * differs (WIP.md Phase 6, PLAN.md §5).
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var manager = SnmpManagerService.builder("127.0.0.1", 161)
 *     .timeoutMs(3000)
 *     .retries(1)
 *     .build();
 * manager.connect(ctx);
 * SnmpPdu.Response response = manager.get(
 *         ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
 * }</pre>
 *
 * @since 0.3.0
 */
public final class SnmpManagerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(SnmpManagerService.class);

    private static final long DEFAULT_TIMEOUT_MS = 5000;
    private static final int DEFAULT_RETRIES = 2;

    private final String host;
    private final int port;
    private final UsmEngine usmEngine;
    private final long timeoutMs;
    private final int retries;
    private final int trapPort;
    private final String community;

    private volatile InetSocketAddress target;
    private volatile UdpDataChannel udpChannel;
    private volatile UdpDataChannel trapChannel;
    private volatile SnmpManagerServiceHandler handler;

    /** In-flight requests: message ID → completion (RFC 3419 ID match). */
    private final ConcurrentHashMap<Integer, CompletableFuture<DatagramPacketInfo>> pending =
            new ConcurrentHashMap<>();
    private final AtomicInteger msgIdCounter = new AtomicInteger(1);

    // SNMPv3 USM state (mirrors the socket branch's SnmpManager)
    private volatile UsmUser currentUser;
    private volatile SecurityLevel securityLevel = SecurityLevel.NO_AUTH_NO_PRIV;
    private volatile byte[] remoteEngineId;
    private volatile int remoteEngineBoots;
    private volatile int remoteEngineTime;

    // Trap listener callback (set before or after connect)
    private volatile Consumer<SnmpMessage> trapCallback;

    // Response message listener (v3 engine discovery, RFC 3414 §4)
    private volatile Consumer<SnmpMessage> responseListener;

    SnmpManagerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "SNMP Manager Service",
                    builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.usmEngine = builder.usmEngine != null
                ? builder.usmEngine
                : new UsmEngine(new byte[]{0x00});
        this.timeoutMs = builder.timeoutMs > 0 ? builder.timeoutMs : DEFAULT_TIMEOUT_MS;
        this.retries = builder.retries >= 0 ? builder.retries : DEFAULT_RETRIES;
        this.trapPort = builder.trapPort;
        // Parity with the socket branch's community constructor: stored,
        // but this branch's encoding path is USM-only (v1/v2c wire form is
        // served by the socket branch — its response matching keys on the
        // message ID, which v1/v2c do not carry on the wire).
        this.community = builder.community;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            var addr = InetAddress.getByName(host);
            this.target = new InetSocketAddress(addr, port);

            // The service owns the socket: non-blocking datagram channel,
            // driven by the channel manager's selector.
            // Family matched to the resolved target: a dual-stack wildcard
            // socket carrying single-stack loopback traffic loses response
            // datagrams on JDK 25 / Darwin 25.6 (WIP.md D-13b).
            var raw = DatagramChannel.open(
                    addr instanceof Inet6Address
                            ? java.net.StandardProtocolFamily.INET6
                            : java.net.StandardProtocolFamily.INET);
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(0)); // wildcard, ephemeral port
            this.udpChannel = udp;

            this.handler = new SnmpManagerServiceHandler(this);
            ctx.registerChannel(this, udp, handler);

            // Optional trap/inform listener: the auxiliary slot — it shares
            // the service's pipeline (the handler routes by channel
            // identity) without occupying the primary slot.
            if (trapPort >= 0) {
                var trapRaw = DatagramChannel.open(
                        addr instanceof Inet6Address
                                ? java.net.StandardProtocolFamily.INET6
                                : java.net.StandardProtocolFamily.INET);
                var trap = new UdpDataChannel(trapRaw);
                trap.bind(new InetSocketAddress(trapPort));
                this.trapChannel = trap;
                ctx.getChannelManager().registerAuxiliaryChannel(this, trap, null);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "SNMP manager connection failed: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                // Auxiliaries before the primary: the primary unregister
                // removes the shared pipeline entry (WIP.md Phase 4).
                var trap = trapChannel;
                if (trap != null) {
                    mgr.unregisterAuxiliaryChannel(this, trap);
                }
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        pending.clear();
        trapChannel = null;
        udpChannel = null;
        transitionTo(ProcessorState.STOPPED);
    }

    // ── SNMP Operations ──

    /**
     * Sends a GET request for the specified OIDs.
     *
     * @param oids the OIDs to retrieve
     * @return the response PDU
     * @throws IOException if communication fails or connect() has not been called
     */
    public SnmpPdu.Response get(ObjectIdentifier... oids) throws IOException {
        VarBindList.Builder builder = VarBindList.builder();
        for (ObjectIdentifier oid : oids) {
            builder.addNull(oid);
        }
        return exchange(new SnmpPdu.GetRequest(nextMsgId(), 0, 0, builder.build()));
    }

    /**
     * Sends a GETNEXT request for the specified OIDs.
     *
     * @param oids the OIDs to get the next values for
     * @return the response PDU
     * @throws IOException if communication fails or connect() has not been called
     */
    public SnmpPdu.Response getNext(ObjectIdentifier... oids) throws IOException {
        VarBindList.Builder builder = VarBindList.builder();
        for (ObjectIdentifier oid : oids) {
            builder.addNull(oid);
        }
        return exchange(new SnmpPdu.GetNextRequest(nextMsgId(), 0, 0, builder.build()));
    }

    /**
     * Sends a GETBULK request.
     *
     * @param nonRepeaters   the number of non-repeating OIDs
     * @param maxRepetitions the maximum repetitions for remaining OIDs
     * @param oids           the OIDs to retrieve
     * @return the response PDU
     * @throws IOException if communication fails or connect() has not been called
     */
    public SnmpPdu.Response getBulk(int nonRepeaters, int maxRepetitions,
                                    ObjectIdentifier... oids) throws IOException {
        VarBindList.Builder builder = VarBindList.builder();
        for (ObjectIdentifier oid : oids) {
            builder.addNull(oid);
        }
        return exchange(new SnmpPdu.GetBulkRequest(nextMsgId(), nonRepeaters,
                maxRepetitions, builder.build()));
    }

    /**
     * Sends a SET request with the given variable bindings.
     *
     * @param varBinds the variable bindings with values to set
     * @return the response PDU
     * @throws IOException if communication fails or connect() has not been called
     */
    public SnmpPdu.Response set(VarBind... varBinds) throws IOException {
        return exchange(new SnmpPdu.SetRequest(nextMsgId(), 0, 0, VarBindList.of(varBinds)));
    }

    /**
     * Sends an INFORM request.
     *
     * @param varBinds the variable bindings
     * @return the response PDU
     * @throws IOException if communication fails or connect() has not been called
     */
    public SnmpPdu.Response inform(VarBind... varBinds) throws IOException {
        return exchange(new SnmpPdu.InformRequest(nextMsgId(), 0, 0, VarBindList.of(varBinds)));
    }

    // ── USM state (parity with the socket branch) ──

    /** Sets the current USM user and security level for subsequent requests. */
    public void setUser(UsmUser user, SecurityLevel securityLevel) {
        this.currentUser = user;
        this.securityLevel = securityLevel;
    }

    /** Sets the remote engine timing information (from engine discovery). */
    public void setRemoteEngine(byte[] engineId, int engineBoots, int engineTime) {
        this.remoteEngineId = engineId != null ? engineId.clone() : new byte[0];
        this.remoteEngineBoots = engineBoots;
        this.remoteEngineTime = engineTime;
    }

    /** Returns the USM engine this manager was built with. */
    public UsmEngine usmEngine() {
        return usmEngine;
    }

    /** Returns the trap/inform listener port, or -1 if none was configured. */
    public int trapPort() {
        return trapPort;
    }

    /** Returns the manager-driven request datagram channel (after connect). */
    public UdpDataChannel getUdpChannel() {
        return udpChannel;
    }

    /** Returns the manager-driven trap listener channel (after connect, if configured). */
    public UdpDataChannel getTrapChannel() {
        return trapChannel;
    }

    /**
     * Sets the callback for trap/inform notifications received on the
     * listener channel (the socket branch's
     * {@code startTrapListener} equivalent).
     *
     * @param callback the handler for received traps/informs
     */
    public void setTrapCallback(Consumer<SnmpMessage> callback) {
        this.trapCallback = callback;
    }

    /**
     * Registers a listener for every decoded response message (the full
     * {@link SnmpMessage}, security parameters included).
     *
     * <p>This is the v3 engine-discovery hook (RFC 3414 §4): the
     * first noAuthNoPriv exchange against an unknown agent yields the
     * authoritative engine ID/boots/time from the response's USM
     * security parameters — the only channel a manager has for learning
     * them. The returned PDU alone ({@code get()} etc.) does not carry
     * that information.
     *
     * @param listener the callback (may be null to clear)
     */
    public void setResponseListener(Consumer<SnmpMessage> listener) {
        this.responseListener = listener;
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

    /**
     * Returns true when the given channel is this service's trap listener
     * channel — the handler routes datagrams by this identity.
     */
    boolean isTrapChannel(DataChannel channel) {
        var trap = trapChannel;
        return trap != null && trap == channel;
    }

    /**
     * Called by the channel handler when a response datagram arrives on
     * the request channel. Matches by message ID; a stray datagram is
     * never accepted as the answer (RFC 3419).
     */
    void onDatagram(DatagramPacketInfo packet) {
        try {
            var message = SnmpCodec.decodeMessage(packet.toByteArray());
            var future = pending.get(message.msgId());
            if (future != null) {
                future.complete(packet);
            }
            // Unknown ID: a stray datagram on this ephemeral port — ignore.
        } catch (RuntimeException e) {
            // Undecodable datagram — ignore, as the socket branch does.
        }
    }

    /**
     * Called by the channel handler when a datagram arrives on the trap
     * listener channel.
     */
    void onTrapDatagram(DatagramPacketInfo packet) {
        var callback = trapCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.accept(SnmpCodec.decodeMessage(packet.toByteArray()));
        } catch (Exception e) {
            // Parity with the socket branch: a bad trap datagram is logged,
            // the listener keeps running.
            LOG.error("Error processing trap/inform", e);
        }
    }

    // ── Request handling ──

    private int nextMsgId() {
        return msgIdCounter.getAndIncrement();
    }

    /**
     * One request/response exchange with the retransmission policy of the
     * socket branch: the same encoded message (same message ID — RFC 3419)
     * is re-sent on each timed-out attempt.
     */
    private SnmpPdu.Response exchange(SnmpPdu pdu) throws IOException {
        var udp = udpChannel;
        var target = this.target;
        if (udp == null || target == null) {
            throw new IllegalStateException("connect() has not been called");
        }

        // The request envelope is built by the shared transport-agnostic
        // core (USM security included — RFC 3414); only the datagram I/O
        // below is service-branch.
        int msgId = nextMsgId();
        SnmpMessage msg = SnmpMessageExchange.buildRequest(msgId, securityLevel,
                remoteEngineId, remoteEngineBoots, remoteEngineTime,
                currentUser, pdu);
        byte[] encoded = SnmpMessageExchange.finalizeRequest(msg, remoteEngineId,
                remoteEngineBoots, remoteEngineTime, currentUser, usmEngine);

        for (int attempt = 0; attempt <= retries; attempt++) {
            var future = new CompletableFuture<DatagramPacketInfo>();
            pending.put(msgId, future);
            try {
                udp.sendTo(ByteBuffer.wrap(encoded), target);
                try {
                    DatagramPacketInfo packet =
                            future.get(timeoutMs, TimeUnit.MILLISECONDS);
                    SnmpMessage responseMsg =
                            SnmpCodec.decodeMessage(packet.toByteArray());
                    var listener = responseListener;
                    if (listener != null) {
                        try {
                            listener.accept(responseMsg);
                        } catch (RuntimeException e) {
                            LOG.debug("Response listener failed", e);
                        }
                    }
                    // USM security in reverse: verify the digest, decrypt
                    // the scoped data (noAuthNoPriv passes through).
                    return SnmpMessageExchange.decodeSecureResponse(
                            packet.toByteArray(), currentUser, usmEngine);
                } catch (TimeoutException e) {
                    if (attempt >= retries) {
                        throw new IOException(
                                "Request timed out after %d attempts".formatted(retries + 1), e);
                    }
                    LOG.debug("Timeout on attempt {}, retrying", attempt + 1);
                } catch (ExecutionException e) {
                    throw e.getCause() instanceof IOException ioe
                            ? ioe : new IOException(e.getCause());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Request interrupted", e);
            } finally {
                pending.remove(msgId, future);
            }
        }
        throw new IOException("Request failed after retransmission");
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
        private String name = "snmp-manager";
        private java.util.List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private UsmEngine usmEngine;
        private long timeoutMs;
        private int retries;
        private int trapPort = -1;
        private String community;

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
        public Builder usmEngine(UsmEngine engine) { this.usmEngine = engine; return this; }
        /** Per-attempt response timeout (default 5000 ms). */
        public Builder timeoutMs(long ms) { this.timeoutMs = ms; return this; }
        /** Retransmission attempts after the first (default 2). */
        public Builder retries(int retries) { this.retries = retries; return this; }
        /** Optional trap/inform listener port (-1 = none, the default). */
        public Builder trapPort(int port) { this.trapPort = port; return this; }
        /**
         * SNMPv1/v2c community string — stored for parity with the socket
         * branch's constructor; the encoding path is USM-only on both
         * branches.
         */
        public Builder community(String c) { this.community = c; return this; }
        public SnmpManagerService build() { return new SnmpManagerService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
