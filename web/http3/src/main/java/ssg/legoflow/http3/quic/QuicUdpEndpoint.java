package ssg.legoflow.http3.quic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.http3.transport.QuicDatagramSink;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.concurrent.locks.LockSupport;

/**
 * The live UDP endpoint of a single QUIC connection — the branch-
 * agnostic composition of every golden-pinned primitive of the
 * socket-wiring effort:
 *
 * <ul>
 *   <li>{@link QuicPacketCodec} (C1) — wire encode/decode,</li>
 *   <li>{@link QuicPacketProtection} + {@link QuicKeySchedule} +
 *       {@link QuicHeaderProtection} (C2) — per-packet protection,</li>
 *   <li>{@link QuicTlsHandshake} (C3) — the self-contained TLS 1.3 of
 *       the QUIC profile over the CRYPTO stream,</li>
 *   <li>{@link QuicLossDetection} + {@link QuicCongestionController}
 *       (RFC 9002) — loss recovery and congestion control, wired to
 *       the real send/receive cycle (C4).</li>
 * </ul>
 *
 * <p>Transport-branch seam (the {@code CoapDatagramSink} shape,
 * iot/coap WIP D-30): the endpoint owns no channel. Outbound packets
 * leave through a {@link QuicDatagramSink}; inbound datagrams are fed
 * through {@link #onDatagram(ByteBuffer, SocketAddress)}. The loopback
 * and service branches pass different sinks — the protocol logic is
 * the same code either way (no core fork per branch).</p>
 *
 * <p>Receive discipline (Protocol Fix Discipline, against the pinned
 * rfc9000.txt / rfc9001.txt): the Packet Number Length of byte 0 is
 * protected by header protection in BOTH header forms (§17.2 "Packet
 * Number Length … These bits are protected"), so the pnLen is
 * recovered by a bounded 4-candidate search — each candidate unmasks
 * byte 0 (self-consistency: the unmasked low two bits must read back
 * the candidate, the reserved bits must be zero) and the AEAD tag
 * check of {@link QuicPacketProtection#unprotect} is the final
 * verifier. The FULL packet number for the nonce is reconstructed
 * per RFC 9001 §5.3 (largest-received window); an out-of-window
 * reconstruction discards the packet.</p>
 *
 * <p>Key selection per RFC 9001 §5.2: Initial packets of either
 * direction ride the keys derived from the client's ORIGINAL
 * destination CID ({@code initialKeys(ODCID, senderIsClient)});
 * Handshake and 1-RTT keys are exported by the handshake at each
 * phase transition ({@link QuicTlsHandshake#sendKeys}/
 * {@link QuicTlsHandshake#receiveKeys}). A packet at a level whose
 * receive keys are not yet derived is discarded (RFC 9001 §5.1).</p>
 *
 * <p>Thread model: one endpoint is driven by (a) the thread that
 * feeds {@code onDatagram} and application sends, and (b) the
 * recovery virtual thread that runs the loss-detection/PTO tick. All
 * state transitions are serialized on the endpoint monitor.</p>
 *
 * @since 0.3.0
 */
public final class QuicUdpEndpoint implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(QuicUdpEndpoint.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The fixed connection ID length used by both roles (RFC 9000 §18.2). */
    public static final int INITIAL_CID_LENGTH = 8;

    /**
     * The smallest allowed maximum datagram size (RFC 9000 §14.1). A
     * client MUST expand the payload of ALL UDP datagrams carrying
     * Initial packets to at least this size (PADDING frames or
     * coalescing); a server MUST do the same for ack-eliciting Initials,
     * and a server MUST DISCARD Initials in smaller datagrams.
     * Spec-conformant stacks enforce the discard — aioquic's serve()
     * demux will not even create the connection for a sub-1200 Initial.
     */
    public static final int MIN_INITIAL_DATAGRAM_SIZE = 1200;

    /** A delivered stream segment. */
    public record StreamData(long streamId, long offset, byte[] data, boolean fin) {
    }

    /** A sent packet retained for loss recovery. */
    public record SentPacket(long packetNumber, QuicPacketType type, List<QuicFrame> frames,
                             int bytes, long sentTimeNs) {
    }

    /** The protection keys for one send direction: the AEAD + RFC 9001 key/iv/hp triple. */
    private record ProtectKeys(QuicAead.Algorithm aead, QuicKeySchedule.QuicTlsKeys keys) {
    }

    /** A successfully unmasked packet: the full unprotected bytes + the reconstructed full pn. */
    private record Unprotected(byte[] full, long fullPacketNumber) {
    }

    private final QuicTlsHandshake.Role role;
    private final QuicTlsHandshake tls;
    private final QuicSettings settings;
    private final QuicDatagramSink sink;
    private final QuicPacketCodec codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
    private final QuicLossDetection lossDetection;
    private final QuicCongestionController congestion;
    private final LongSupplier clock;

    /** The client's original destination CID (the Initial-key derivation input, RFC 9001 §5.2). */
    private final byte[] originalDcid;
    /** The local (source) connection ID. */
    private final byte[] localScid;

    private volatile byte[] peerScid;
    private volatile SocketAddress peerAddress;
    private volatile String negotiatedAlpn;
    private volatile String negotiatedCipherSuite;
    private volatile QuicSettings peerSettings;
    private volatile boolean handshakeComplete;
    private volatile boolean serverFlightSent;
    /** The end of THIS endpoint's own CRYPTO stream: the offset at which the next
     * CRYPTO frame this endpoint sends continues (the client's Finished follows
     * its ClientHello; the server's NewSessionTicket follows the post flight). */
    /**
     * Per-flow CRYPTO send offsets (RFC 9001 §4: per-level flows). The
     * INITIAL flow carries exactly one flight per role (ClientHello /
     * ServerHello) and no continuation, so it needs no offset.
     */
    private long myHandshakeOffset;
    private long myOneRttOffset;
    private final AtomicBoolean open = new AtomicBoolean(true);

    private final long[] nextPacketNumber = new long[QuicLossDetection.PacketNumberSpace.values().length];
    private final long[] largestReceivedPacket = new long[QuicLossDetection.PacketNumberSpace.values().length];
    private final long[] largestAckedSent = new long[QuicLossDetection.PacketNumberSpace.values().length];

    @SuppressWarnings("unchecked")
    private final Map<Long, SentPacket>[] sentBySpace = Arrays.stream(QuicLossDetection.PacketNumberSpace.values())
            .map(s -> new HashMap<Long, SentPacket>()).toArray(HashMap[]::new);
    @SuppressWarnings("unchecked")
    private final NavigableSet<Long>[] receivedBySpace = Arrays.stream(QuicLossDetection.PacketNumberSpace.values())
            .map(s -> new TreeSet<Long>()).toArray(TreeSet[]::new);

    private final Deque<List<QuicFrame>> pendingData = new ArrayDeque<>();

    // Stream reassembly (receive) and send offsets.
    private final Map<Long, Long> streamNextOffset = new HashMap<>();
    private final Map<Long, NavigableMap<Long, QuicFrame.Stream>> streamPending = new HashMap<>();
    private final Map<Long, Long> streamSentEnd = new HashMap<>();

    private volatile Consumer<StreamData> streamListener;
    private volatile Consumer<QuicUdpEndpoint> handshakeCompleteListener;
    /** The close listener carries the RAW transport error code — a CRYPTO_ERROR
     * (0x0100 + alert, RFC 9001 §4.8) has no {@link QuicErrorCode} mapping. */
    private volatile Consumer<Long> closeListener;
    private volatile Thread timerThread;

    // ------------------------------------------------------------------
    // Factories
    // ------------------------------------------------------------------

    /**
     * Creates the client endpoint. A random 8-byte destination CID is
     * generated as the original DCID (RFC 9000 §7.2); call
     * {@link #start()} to send the ClientHello flight.
     *
     * @param peer    the server's socket address
     * @param settings the local transport parameters
     * @param sink    the datagram sink (loopback or service branch)
     * @param trust   the server-certificate validation policy
     * @param alpn    the ALPN protocol list (e.g. {@code ["h3"]})
     */
    public static QuicUdpEndpoint client(SocketAddress peer, QuicSettings settings,
            QuicDatagramSink sink, QuicTls13Trust trust, List<String> alpn) {
        return client(peer, settings, sink, trust, alpn, System::nanoTime);
    }

    /**
     * Client factory with an injected monotonic nanosecond clock — the
     * deterministic-test seam for the loss-recovery branches (no
     * behavior change with the default {@code System::nanoTime}).
     */
    static QuicUdpEndpoint client(SocketAddress peer, QuicSettings settings,
            QuicDatagramSink sink, QuicTls13Trust trust, List<String> alpn, LongSupplier clock) {
        return client(peer, settings, sink, trust, alpn, clock, INITIAL_CID_LENGTH);
    }

    /**
     * Client factory with a non-default local CID length — the seam
     * for the asymmetric-CID interop pin. RFC 9000 §18.2 permits
     * CIDs of 0-20 bytes and real peers choose their own length:
     * quic-go (the C6b caddy reference) uses a 4-byte source CID
     * against this endpoint's 8-byte default — the asymmetry that
     * broke the inbound short-header measurement.
     */
    static QuicUdpEndpoint client(SocketAddress peer, QuicSettings settings,
            QuicDatagramSink sink, QuicTls13Trust trust, List<String> alpn, LongSupplier clock,
            int localCidLength) {
        Objects.requireNonNull(peer, "peer must not be null");
        String host = peer instanceof InetSocketAddress isa ? isa.getHostString() : null;
        byte[] scid = randomCid(localCidLength);
        var tls = QuicTlsHandshake.client(host, alpn, settings, scid, trust);
        return new QuicUdpEndpoint(QuicTlsHandshake.Role.CLIENT, tls, settings, sink,
                randomCid(), scid, peer, clock); // ODCID: "MUST be at least 8 bytes" (§7.2)
    }

    /**
     * Creates the server endpoint for the connection identified by the
     * client's original destination CID (the Initial-key derivation
     * input of RFC 9001 §5.2). The server's random 8-byte source CID is
     * generated internally (RFC 9000 §18.2).
     *
     * @param originalDcid the client's initial destination CID as received
     * @param settings     the local transport parameters
     * @param sink         the datagram sink
     * @param chain        the certificate chain to present, end-entity first
     * @param key          the private key of the end-entity certificate
     * @param sendTicket   whether to send a post-handshake NewSessionTicket
     */
    public static QuicUdpEndpoint server(byte[] originalDcid, QuicSettings settings,
            QuicDatagramSink sink, X509Certificate[] chain, PrivateKey key, boolean sendTicket) {
        return server(originalDcid, settings, sink, chain, key, sendTicket, System::nanoTime);
    }

    /** Server factory with an injected clock (see the client variant). */
    static QuicUdpEndpoint server(byte[] originalDcid, QuicSettings settings,
            QuicDatagramSink sink, X509Certificate[] chain, PrivateKey key, boolean sendTicket,
            LongSupplier clock) {
        Objects.requireNonNull(originalDcid, "originalDcid must not be null");
        byte[] scid = randomCid();
        var tls = QuicTlsHandshake.server(settings, scid, originalDcid, chain, key, sendTicket);
        return new QuicUdpEndpoint(QuicTlsHandshake.Role.SERVER, tls, settings, sink,
                originalDcid.clone(), scid, null, clock);
    }

    private static byte[] randomCid() {
        return randomCid(INITIAL_CID_LENGTH);
    }

    private static byte[] randomCid(int length) {
        byte[] cid = new byte[length];
        RANDOM.nextBytes(cid);
        return cid;
    }

    private QuicUdpEndpoint(QuicTlsHandshake.Role role, QuicTlsHandshake tls, QuicSettings settings,
            QuicDatagramSink sink, byte[] originalDcid, byte[] localScid, SocketAddress peer,
            LongSupplier clock) {
        this.role = role;
        this.tls = tls;
        this.settings = settings;
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.originalDcid = originalDcid;
        this.localScid = localScid;
        // The inbound short-header DCID is always THIS endpoint's own
        // SCID (RFC 9000 §17.3.1, recipient-chosen) — see
        // #shortHeaderLength — so the codec's short-header DCID read
        // uses the local length in BOTH roles.
        codec.setShortHeaderCidLength(localScid.length);
        this.peerAddress = peer;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.lossDetection = new QuicLossDetection(clock);
        this.congestion = new QuicCongestionController();
        Arrays.fill(largestReceivedPacket, -1L);
        Arrays.fill(largestAckedSent, -1L);
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /**
     * Starts the endpoint: the client sends the ClientHello flight
     * (CRYPTO offset 0 in the Initial packet number space); both roles
     * start the recovery thread. Idempotent.
     */
    public void start() {
        sendInitialFlight();
        startTimerThread();
    }

    /**
     * Sends the client's ClientHello flight (the server sends nothing
     * until it receives one). Package-private so the deterministic
     * pin tests can drive the send path without the live timer thread.
     */
    void sendInitialFlight() {
        if (role == QuicTlsHandshake.Role.CLIENT) {
            synchronized (this) {
                if (!open.get()) {
                    throw new IllegalStateException("endpoint is closed");
                }
                emit(QuicPacketType.INITIAL, List.of(new QuicFrame.Crypto(0, tls.clientHelloFlight())));
            }
        }
    }

    private void startTimerThread() {
        var existing = timerThread;
        if (existing != null) {
            return;
        }
        var t = Thread.ofVirtual()
                .name("quic-recovery-" + Integer.toHexString(Arrays.hashCode(localScid)))
                .start(this::recoveryLoop);
        timerThread = t;
    }

    /**
     * Closes the connection gracefully (CONNECTION_CLOSE with NO_ERROR
     * at the highest key level available) and stops the recovery
     * thread. Idempotent.
     */
    @Override
    public void close() {
        closeWithSend(QuicErrorCode.NO_ERROR.code(), "no error");
    }

    /**
     * Fails the connection: sends CONNECTION_CLOSE with the given
     * transport error code and stops.
     *
     * @param error  the transport error code
     * @param reason a human-readable reason (the frame's reason phrase)
     */
    public void fail(QuicErrorCode error, String reason) {
        closeWithSend(error.code(), reason);
    }

    private synchronized void closeWithSend(long errorCode, String reason) {
        if (!open.get()) {
            return;
        }
        try {
            QuicPacketType level = tls.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT) != null
                    ? QuicPacketType.ONE_RTT
                    : tls.sendKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE) != null
                    ? QuicPacketType.HANDSHAKE
                    : QuicPacketType.INITIAL;
            emit(level, List.of(new QuicFrame.ConnectionClose(
                    errorCode, 0, reason.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        } catch (Exception e) {
            LOG.debug("CONNECTION_CLOSE emit failed", e);
        }
        stopWith(errorCode);
    }

    /** Stops without sending (the peer already told us to go away). */
    private synchronized void stopWith(long errorCode) {
        if (!open.get()) {
            return;
        }
        open.set(false);
        if (closeListener != null) {
            closeListener.accept(errorCode);
        }
        wakeTimer();
    }

    /** Returns whether the endpoint is still open. */
    public boolean isOpen() {
        return open.get();
    }

    // ------------------------------------------------------------------
    // Key selection (RFC 9001 §5.2)
    // ------------------------------------------------------------------

    private ProtectKeys sendProtectKeys(QuicPacketType type) {
        return switch (type) {
            case INITIAL -> new ProtectKeys(QuicAead.Algorithm.AEAD_AES_128_GCM,
                    // sender keys: this endpoint's direction
                    QuicKeySchedule.initialKeys(originalDcid, role == QuicTlsHandshake.Role.CLIENT));
            case HANDSHAKE, ZERO_RTT -> trafficKeys(tls.sendKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE));
            case ONE_RTT -> trafficKeys(tls.sendKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT));
            default -> throw new IllegalArgumentException("Not a protectable send type: " + type);
        };
    }

    private ProtectKeys receiveProtectKeys(QuicPacketType type) {
        return switch (type) {
            case INITIAL -> new ProtectKeys(QuicAead.Algorithm.AEAD_AES_128_GCM,
                    // the SENDER's initial keys derive the flight's keys
                    QuicKeySchedule.initialKeys(originalDcid, role == QuicTlsHandshake.Role.SERVER));
            case HANDSHAKE, ZERO_RTT -> trafficKeys(tls.receiveKeys(QuicTlsHandshake.SecurityPhase.HANDSHAKE));
            case ONE_RTT -> trafficKeys(tls.receiveKeys(QuicTlsHandshake.SecurityPhase.ONE_RTT));
            default -> throw new IllegalArgumentException("Not a protectable receive type: " + type);
        };
    }

    private static ProtectKeys trafficKeys(QuicTlsHandshake.TrafficKeys tk) {
        Objects.requireNonNull(tk, "traffic keys not yet derived — packet must be discarded");
        return new ProtectKeys(tk.aead(),
                new QuicKeySchedule.QuicTlsKeys(tk.key(), tk.iv(), tk.hp()));
    }

    // ------------------------------------------------------------------
    // Send path
    // ------------------------------------------------------------------

    /**
     * Sends one QUIC packet carrying the given frames. Application
     * (1-RTT) stream data is gated by the congestion window — when the
     * window is exhausted the frames queue and drain on ACKs
     * (RFC 9002 §7); handshake data is exempt (RFC 9002 §7.2: handshake
     * packets MUST be sent even when the window is zero).
     *
     * @param type   the packet type (selects the space and the keys)
     * @param frames the frames to carry
     */
    public void sendFrames(QuicPacketType type, List<QuicFrame> frames) {
        synchronized (this) {
            if (!open.get()) {
                throw new IllegalStateException("endpoint is closed");
            }
            if (type == QuicPacketType.ONE_RTT
                    && frames.stream().anyMatch(QuicFrame.Stream.class::isInstance)
                    && !congestion.canSend()) {
                pendingData.add(List.copyOf(frames));
                return;
            }
            emit(type, frames);
        }
    }

    /**
     * Sends application data on a stream (1-RTT STREAM frame, with the
     * stream offset). Requires a completed handshake.
     *
     * @param streamId the stream ID
     * @param data     the bytes to send
     * @param fin      whether this is the stream's final data
     */
    public void sendStreamData(long streamId, byte[] data, boolean fin) {
        synchronized (this) {
            if (!open.get()) {
                throw new IllegalStateException("endpoint is closed");
            }
            if (!handshakeComplete) {
                throw new IllegalStateException("handshake not complete — cannot send stream data");
            }
            long offset = streamSentEnd.getOrDefault(streamId, 0L);
            // The frame carries its send offset; a queued batch keeps it,
            // so the offset bookkeeping advances at the call site either way.
            var frames = List.<QuicFrame>of(new QuicFrame.Stream(streamId, offset, data.clone(), fin));
            streamSentEnd.put(streamId, offset + data.length);
            if (!congestion.canSend()) {
                pendingData.add(frames); // drain on ACKs (RFC 9002 §7)
            } else {
                emit(QuicPacketType.ONE_RTT, frames);
            }
        }
    }

    /**
     * Assembles, protects, and sinks one packet; records it for loss
     * recovery. The caller holds the endpoint monitor.
     */
    private void emit(QuicPacketType type, List<QuicFrame> frames) {
        var space = spaceOf(type);
        long pn = nextPacketNumber[space.ordinal()]++;
        var frameList = new ArrayList<>(frames);
        var packet = new QuicPacket(type, destinationCid(), localScid, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), pn, frameList);
        var meta = codec.encodePacketMeta(packet);
        // Two floors on the protected packet size (header ‖ ciphertext ‖ tag):
        // 1. RFC 9001 §5.5 — header protection samples the 16 ciphertext
        //    bytes at pnOffset + 4, so the packet must reach pnOffset + 20.
        // 2. RFC 9000 §14.1 — a client MUST expand the payload of ALL UDP
        //    datagrams carrying Initial packets to >= 1200 bytes, and a
        //    server MUST do the same for ack-eliciting Initials (a CRYPTO
        //    flight is always ack-eliciting). Spec-conformant stacks DROP
        //    a sub-1200 Initial datagram without creating the connection
        //    (aioquic's serve() demux never even builds the QuicConnection)
        //    — the C6a interop failure: lego's 255-byte ClientHello Initial
        //    was silently dropped and the handshake stalled on the first
        //    flight.
        boolean expandInitial = type == QuicPacketType.INITIAL
                && (role == QuicTlsHandshake.Role.CLIENT
                        || frames.stream().anyMatch(QuicUdpEndpoint::isAckEliciting));
        int minProtected = Math.max(meta.pnOffset() + 20,
                expandInitial ? MIN_INITIAL_DATAGRAM_SIZE : 0);
        // Both floors are met with in-packet PADDING frames (RFC 9000
        // §19.1: a single 0x00 type byte each — the padding is INSIDE the
        // packet, covered by the Length field, and encrypted like the rest
        // of the payload; a zero tail AFTER the packet would be outside
        // the Length-delimited packet). Small frames (PING,
        // HANDSHAKE_DONE, ACK) hit the sample floor; Initial flights hit
        // the 1200 floor.
        while (meta.packet().length + QuicAead.TAG_LENGTH < minProtected) {
            for (int i = 0; i < minProtected - meta.packet().length - QuicAead.TAG_LENGTH; i++) {
                frameList.add(new QuicFrame.Padding());
            }
            packet = new QuicPacket(type, destinationCid(), localScid, QuicPacket.EMPTY,
                    QuicPacket.EMPTY, List.of(), pn, frameList);
            meta = codec.encodePacketMeta(packet);
        }
        var keys = sendProtectKeys(type);
        byte[] protectedPacket = QuicPacketProtection.protect(keys.aead(), keys.keys(),
                meta.header(), meta.pnOffset(), meta.pnLength(),
                type != QuicPacketType.ONE_RTT, pn, meta.payload());
        var address = peerAddress;
        if (address == null) {
            throw new IllegalStateException("no peer address — nothing to send to");
        }
        try {
            sink.send(ByteBuffer.wrap(protectedPacket), address);
        } catch (IOException e) {
            throw new UncheckedIOException("datagram send failed", e);
        }
        recordSent(type, pn, protectedPacket.length, frames);
        wakeTimer();
    }

    /** Records a sent packet for loss detection, congestion, and retransmission. */
    private void recordSent(QuicPacketType type, long pn, int bytes, List<QuicFrame> frames) {
        var space = spaceOf(type);
        var sent = new SentPacket(pn, type, List.copyOf(frames), bytes, clock.getAsLong());
        sentBySpace[space.ordinal()].put(pn, sent);
        if (frames.stream().anyMatch(QuicUdpEndpoint::isAckEliciting)) {
            lossDetection.onPacketSent(space, pn, true, bytes);
            congestion.onPacketSent(bytes);
        }
    }

    /** The destination CID: the peer's SCID once learned, the ODCID until then. */
    private byte[] destinationCid() {
        var peer = peerScid;
        return peer != null ? peer : originalDcid;
    }

    private static boolean isAckEliciting(QuicFrame frame) {
        // RFC 9000 §3.2: everything except ACK, PADDING, CONNECTION_CLOSE.
        return !(frame instanceof QuicFrame.Ack
                || frame instanceof QuicFrame.Padding
                || frame instanceof QuicFrame.ConnectionClose
                || frame instanceof QuicFrame.ConnectionCloseApp);
    }

    private static QuicLossDetection.PacketNumberSpace spaceOf(QuicPacketType type) {
        return switch (type) {
            case INITIAL -> QuicLossDetection.PacketNumberSpace.INITIAL;
            case HANDSHAKE, ZERO_RTT -> QuicLossDetection.PacketNumberSpace.HANDSHAKE;
            case ONE_RTT -> QuicLossDetection.PacketNumberSpace.APPLICATION_DATA;
            case RETRY, VERSION_NEGOTIATION ->
                    throw new IllegalArgumentException("No packet number space for " + type);
        };
    }

    private static QuicPacketType typeOf(QuicLossDetection.PacketNumberSpace space) {
        return switch (space) {
            case INITIAL -> QuicPacketType.INITIAL;
            case HANDSHAKE -> QuicPacketType.HANDSHAKE;
            case APPLICATION_DATA -> QuicPacketType.ONE_RTT;
        };
    }

    /** Drains queued application data while the congestion window allows. */
    private void drainPendingData() {
        while (!pendingData.isEmpty() && congestion.canSend()) {
            var frames = pendingData.poll();
            emit(QuicPacketType.ONE_RTT, frames);
        }
    }

    // ------------------------------------------------------------------
    // Receive path
    // ------------------------------------------------------------------

    /**
     * Feeds one inbound datagram (the branch's receive loop or the
     * channel-manager dispatch calls this). A datagram that fails
     * validation — unknown key level, pnLen candidate search, AEAD
     * tag, or frame decode — is discarded, never thrown at the
     * dispatcher (a bad datagram must not take down the feeding
     * thread).
     *
     * @param data    the datagram bytes (consumed)
     * @param sender  the datagram's source address (the server endpoint
     *                learns/updates its peer address from it)
     */
    public void onDatagram(ByteBuffer data, SocketAddress sender) {
        int len = data.remaining();
        if (len < 5 || !open.get()) {
            return; // RFC 9000 §12: too small to be a QUIC packet
        }
        byte[] packet = new byte[len];
        data.get(packet);
        int b0 = packet[0] & 0xFF;
        try {
            if ((b0 & 0x80) == 0) {
                onShortPacket(packet, 0, sender);
            } else if ((b0 & 0x40) == 0) {
                return; // zero Fixed Bit: discard (RFC 9000 §17.2)
            } else {
                onLongPacket(packet, sender);
            }
        } catch (QuicTlsException e) {
            // RFC 9001 §4.8: the CRYPTO_ERROR code is 0x0100 + the alert code.
            LOG.warn("TLS failure closing the connection (code {}): {}", e.quicErrorCode(), e.getMessage());
            closeWithSend(e.quicErrorCode(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.warn("Datagram processing failed (discarded): {}", e.getMessage());
        }
    }

    /**
     * Feeds the long-header packets of one inbound datagram. A datagram
     * may COALESCE multiple QUIC packets in order of increasing
     * encryption level (Initial, 0-RTT, Handshake — and a short-header
     * packet only as the LAST one): RFC 9000 §12.2 — "Receivers MUST be
     * able to process coalesced packets ... The receiver of coalesced
     * QUIC packets MUST individually process each QUIC packet ... if
     * decryption fails ... the receiver MAY either discard or buffer
     * the packet for later processing and MUST attempt to process the
     * remaining packets." The Length field delimits each packet's
     * protected region, so each packet is SLICED out before
     * unprotection — the AEAD tag never spans into a coalesced sibling
     * (aioquic's server coalesces its Initial + Handshake flights into
     * one datagram; the C6a interop stall: lego unprotecting the whole
     * 1200-byte datagram as one packet failed every tag and silently
     * dropped the entire server flight).
     */
    private void onLongPacket(byte[] packet, SocketAddress sender) {
        int off = 0;
        while (off < packet.length) {
            int b = packet[off] & 0xFF;
            if ((b & 0x40) == 0) {
                return; // zero Fixed Bit: discard the datagram (RFC 9000 §17.2)
            }
            if ((b & 0x80) == 0) {
                // Short header: no Length field, so it cannot be followed
                // by another packet (§12.2) — the remainder of the
                // datagram is this single 1-RTT packet.
                onShortPacket(packet, off, sender);
                return;
            }
            int typeBits = (b >> 4) & 0x03;
            int version = ((packet[off + 1] & 0xFF) << 24) | ((packet[off + 2] & 0xFF) << 16)
                    | ((packet[off + 3] & 0xFF) << 8) | (packet[off + 4] & 0xFF);
            if (version == 0) {
                // Version Negotiation: no other version is offered — fail loudly.
                fail(QuicErrorCode.PROTOCOL_VIOLATION, "received a Version Negotiation packet");
                return;
            }
            if (version != QuicPacketCodec.QUIC_VERSION_1) {
                return; // unsupported version: discard (RFC 9000 §6.1)
            }
            if (typeBits == 3) {
                // Retry: not implemented (address validation is C6 scope).
                fail(QuicErrorCode.INVALID_TOKEN, "received a Retry packet (not supported)");
                return;
            }
            var type = switch (typeBits) {
                case 0 -> QuicPacketType.INITIAL;
                case 1 -> QuicPacketType.ZERO_RTT;
                default -> QuicPacketType.HANDSHAKE;
            };
            LongHeader hdr;
            try {
                hdr = parseLongHeader(packet, typeBits, off);
            } catch (IllegalArgumentException e) {
                LOG.debug("Long header parse failed (datagram discarded): {}", e.getMessage());
                return;
            }
            synchronized (this) {
                if (!open.get()) {
                    return;
                }
                if (role == QuicTlsHandshake.Role.SERVER && peerAddress == null) {
                    peerAddress = sender;
                }
                learnPeerCid(hdr.scid());
                if (type != QuicPacketType.ZERO_RTT) {
                    // 0-RTT not implemented: skip the packet (and go on
                    // with any coalesced siblings, §12.2).
                    ProtectKeys keys;
                    try {
                        keys = receiveProtectKeys(type);
                    } catch (NullPointerException e) {
                        keys = null; // keys not yet derived: skip (RFC 9001 §5.1)
                    }
                    if (keys != null) {
                        // One QUIC packet per slice: the Length field
                        // delimits this packet's protected region.
                        byte[] slice = Arrays.copyOfRange(packet, off, hdr.packetEnd());
                        var space = spaceOf(type);
                        var unpacked = unpack(slice, hdr.headerLength() - off, true, keys, space);
                        if (unpacked != null) {
                            QuicPacket decoded = null;
                            try {
                                decoded = codec.decodePacket(ByteBuffer.wrap(unpacked.full()));
                            } catch (IllegalArgumentException e) {
                                LOG.debug("Failed to decode long-header packet at offset {}", off, e);
                            }
                            if (decoded != null) {
                                dispatch(decoded, unpacked.fullPacketNumber(), space);
                            }
                        }
                    } else {
                        LOG.debug("Long-header packet {} at offset {} has no receive keys yet", type, off);
                    }
                }
            }
            off = hdr.packetEnd();
        }
    }

    /**
     * Parses the unprotected long-header structure (RFC 9000 §17.2):
     * the CIDs (and the Initial token) are NOT masked by header
     * protection — only byte 0's low four bits and the packet-number
     * bytes are — so the header length is computable from the
     * protected packet.
     *
     * @return the CIDs, the header length (offset after the Length
     *         field, i.e. the packet-number start) and the packet's
     *         absolute end in the datagram — the Length field counts
     *         the protected region (PN ‖ ciphertext ‖ tag), so a
     *         coalesced sibling starts at {@code packetEnd}
     *         (RFC 9000 §12.2)
     */
    private record LongHeader(byte[] dcid, byte[] scid, int headerLength, int packetEnd) {
    }

    private static LongHeader parseLongHeader(byte[] packet, int typeBits, int off) {
        var b = ByteBuffer.wrap(packet);
        b.position(off + 5); // after byte 0 + version
        int dcidLen = b.get() & 0xFF;
        if (dcidLen > 20) {
            throw new IllegalArgumentException("DCID length " + dcidLen + " > 20 (RFC 9000 §17.2)");
        }
        byte[] dcid = new byte[dcidLen];
        b.get(dcid);
        int scidLen = b.get() & 0xFF;
        if (scidLen > 20) {
            throw new IllegalArgumentException("SCID length " + scidLen + " > 20 (RFC 9000 §17.2)");
        }
        byte[] scid = new byte[scidLen];
        b.get(scid);
        if (typeBits == 0) {
            // Initial: Token Length + Token between the SCID and the Length
            long tokenLen = QuicPacketCodec.decodeVarInt(b);
            if (tokenLen > b.remaining()) {
                throw new IllegalArgumentException("Initial token truncated");
            }
            b.position(b.position() + (int) tokenLen);
        }
        long length = QuicPacketCodec.decodeVarInt(b); // Length: protected-region size
        int headerLength = b.position();
        // A malformed Length may overrun the datagram; clamp — the
        // unprotection's AEAD tag check is the real validator.
        int packetEnd = headerLength + (int) Math.min(length, packet.length - headerLength);
        return new LongHeader(dcid, scid, headerLength, packetEnd);
    }

    /**
     * Feeds one inbound short-header (1-RTT) datagram. The header
     * length is byte 0 + THIS endpoint's own source-CID length (the
     * short header carries no length byte; its DCID is the
     * recipient's own CID — RFC 9000 §17.3.1 — see
     * {@link #shortHeaderLength}) — known only after the first long
     * packet, so a short packet before that cannot be unpacked and is
     * discarded.
     */
    private void onShortPacket(byte[] packet, int off, SocketAddress sender) {
        if ((packet[off] & 0x40) == 0) {
            return; // zero Fixed Bit
        }
        var peer = peerScid;
        if (peer == null) {
            return; // peer CID not yet learned
        }
        synchronized (this) {
            if (!open.get()) {
                return;
            }
            if (role == QuicTlsHandshake.Role.SERVER && peerAddress == null) {
                peerAddress = sender;
            }
            ProtectKeys keys;
            try {
                keys = receiveProtectKeys(QuicPacketType.ONE_RTT);
            } catch (NullPointerException e) {
                return; // 1-RTT keys not yet derived: discard
            }
            var space = QuicLossDetection.PacketNumberSpace.APPLICATION_DATA;
            // A short-header packet has no Length field and can only be
            // the LAST packet of a datagram (RFC 9000 §12.2) — the
            // remainder of the datagram is this one packet, start to end.
            byte[] slice = off == 0 ? packet : Arrays.copyOfRange(packet, off, packet.length);
            var unpacked = unpack(slice, shortHeaderLength(localScid.length), false, keys, space);
            if (unpacked == null) {
                return;
            }
            QuicPacket decoded;
            try {
                decoded = codec.decodePacket(ByteBuffer.wrap(unpacked.full()));
            } catch (IllegalArgumentException e) {
                LOG.debug("Frame decode failed (discarded): {}", e.getMessage());
                return;
            }
            dispatch(decoded, unpacked.fullPacketNumber(), space);
        }
    }

    /**
     * Recovers the (protected) Packet Number Length by the bounded
     * candidate search — see the class javadoc — and unprotects the
     * packet. The AEAD tag is the final verifier: a wrong candidate
     * nonce fails the tag and the candidate is dropped.
     *
     * @param packet     ONE protected QUIC packet — a coalesced datagram
     *                   is sliced per packet (RFC 9000 §12.2) before the
     *                   call, so the protected region runs from the
     *                   header to the END of this array
     * @param headerLen  the header length EXCLUDING the packet number — the
     *                   PN field starts at this offset (after the Length
     *                   field for long headers, after the DCID for short),
     *                   so the offset is independent of the candidate pnLen
     * @param longHeader true for long headers (4-bit byte-0 mask)
     * @param keys       the receive keys for the packet type
     * @param space      the packet number space (full-pn reconstruction)
     * @return the unprotected packet, or {@code null} if no candidate verified
     */
    private Unprotected unpack(byte[] packet, int headerLen, boolean longHeader,
                               ProtectKeys keys, QuicLossDetection.PacketNumberSpace space) {
        int pnOffset = headerLen;
        for (int pnLen = 4; pnLen >= 1; pnLen--) {
            int sampleStart = pnOffset + 4;
            if (packet.length < sampleStart + QuicHeaderProtection.SAMPLE_LENGTH) {
                continue; // the sample must sit inside the datagram
            }
            try {
                byte[] sample = Arrays.copyOfRange(packet, sampleStart, sampleStart + QuicHeaderProtection.SAMPLE_LENGTH);
                byte[] mask = QuicHeaderProtection.mask(keys.aead(), keys.keys().hp(), sample);
                // Self-consistency: the unmasked byte 0 must read back the
                // candidate pnLen with zero reserved bits (long: 0x0c;
                // short: reserved 0x18 + the key-phase bit).
                int maskBits = longHeader ? 0x0F : 0x1F;
                byte b0 = (byte) ((packet[0] & 0xFF) ^ (mask[0] & maskBits));
                if (((b0 & 0x03) + 1) != pnLen) {
                    continue; // pnLen self-consistency not met
                }
                if (longHeader ? (b0 & 0x0C) != 0 : ((b0 & 0x18) != 0 || (b0 & 0x04) != 0)) {
                    continue; // reserved bits (long) / reserved + key phase (short)
                }
                // Wire pn from the unmasked header (the mask XOR is an
                // involution) — the full unprotected header, INCLUDING the
                // unmasked packet number (the AAD), is headerLen + pnLen.
                byte[] unprotectedHeader = Arrays.copyOfRange(packet, 0, headerLen + pnLen);
                QuicHeaderProtection.applyMask(unprotectedHeader, pnOffset, pnLen, longHeader, mask);
                long wirePn = QuicHeaderProtection.readPacketNumber(unprotectedHeader, pnOffset, pnLen);
                long fullPn = reconstructPacketNumber(space, wirePn, pnLen);
                if (fullPn < 0) {
                    continue; // outside the peer's plausible window
                }
                var decrypted = QuicPacketProtection.unprotect(keys.aead(), keys.keys(), packet,
                        headerLen + pnLen, pnOffset, pnLen, longHeader, fullPn);
                if (decrypted.wirePacketNumber() != wirePn) {
                    continue; // the AEAD-verified pn did not survive reconstruction
                }
                byte[] full = new byte[packet.length];
                System.arraycopy(unprotectedHeader, 0, full, 0, unprotectedHeader.length);
                System.arraycopy(decrypted.payload(), 0, full, unprotectedHeader.length,
                        decrypted.payload().length);
                return new Unprotected(full, fullPn);
            } catch (RuntimeException e) {
                // A wrong pnLen candidate fails self-consistency or the
                // AEAD tag check (QuicAead.decrypt throws on a tag
                // mismatch) — that is the bounded search working, not a
                // protocol error: try the next candidate.
            }
        }
        return null;
    }

    /**
     * Reconstructs the FULL packet number from its truncated wire form
     * (RFC 9001 §5.3): the candidate is the value in the largest-
     * received window whose low {@code 8·pnLen} bits equal the wire
     * number; an out-of-window candidate (distance ≥ 2^(8·pnLen−1)
     * from the largest received) is a discard signal.
     *
     * @return the reconstructed full packet number, or -1 to discard
     */
    private long reconstructPacketNumber(QuicLossDetection.PacketNumberSpace space,
                                         long wirePn, int pnLen) {
        long mod = 1L << (8L * pnLen);
        long largest = largestReceivedPacket[space.ordinal()];
        long base = largest >= 0 ? largest - (largest % mod) : 0;
        long candidate = base + wirePn;
        if (largest >= 0) {
            long window = 1L << (8L * pnLen - 1);
            if (candidate < largest - window || candidate > largest + window) {
                return -1;
            }
        }
        return candidate;
    }

    /**
     * The unprotected short-header prefix length (byte 0 + DCID) of an
     * inbound 1-RTT packet. RFC 9000 §17.3.1: the short-header
     * Destination Connection ID is "a connection ID that is chosen by
     * the intended recipient of the packet" — for a packet THIS
     * endpoint receives, that is THIS endpoint's own source CID
     * ({@code localScid}) — in BOTH roles: a client's short packet
     * carries the server's own SCID (the CID the client was told to
     * address it with), and a server's short packet carries the
     * client's own SCID. The OUTBOUND DCID is the peer's CID
     * ({@link #destinationCid()}); the INBOUND one is its own — and
     * measuring an inbound header with the peer's CID length (the
     * outbound rule) is exactly the C6b break: quic-go (caddy)
     * clients use a 4-byte source CID against this endpoint's 8, so
     * pnOffset was 5 instead of 9, the header-protection sample
     * shifted, the pnLen self-consistency failed for every candidate,
     * and every inbound caddy 1-RTT packet was silently discarded
     * (live-capture evidence: the service demux, which reads the
     * fixed 8-byte server CID, routed those same packets — the DCID
     * was the server's own 8-byte SCID).
     */
    static int shortHeaderLength(int localScidLen) {
        return 1 + localScidLen;
    }

    /** Learns the peer's source CID (first long packet) for reply addressing + short headers. */
    private void learnPeerCid(byte[] scid) {
        if (peerScid == null && scid.length > 0) {
            peerScid = scid.clone();
        }
    }

    /** Dispatches the frames of one verified, decoded packet. */
    private void dispatch(QuicPacket packet, long fullPn, QuicLossDetection.PacketNumberSpace space) {
        largestReceivedPacket[space.ordinal()] =
                Math.max(largestReceivedPacket[space.ordinal()], fullPn);
        boolean ackEliciting = false;
        for (var frame : packet.frames()) {
            switch (frame) {
                case QuicFrame.Crypto c -> onCryptoFrame(c, switch (space) {
                    case INITIAL -> QuicTlsHandshake.SecurityPhase.INITIAL;
                    case HANDSHAKE -> QuicTlsHandshake.SecurityPhase.HANDSHAKE;
                    case APPLICATION_DATA -> QuicTlsHandshake.SecurityPhase.ONE_RTT;
                });
                case QuicFrame.Ack a -> onAckFrame(a, space);
                case QuicFrame.Stream s -> onStreamFrame(s);
                case QuicFrame.ConnectionClose c -> {
                    LOG.info("CONNECTION_CLOSE received: {} ({})", c.errorCode(),
                            new String(c.reason(), java.nio.charset.StandardCharsets.UTF_8));
                    stopWith(c.errorCode());
                    return;
                }
                case QuicFrame.ConnectionCloseApp c -> {
                    LOG.info("CONNECTION_CLOSE_APP received: {} ({})", c.errorCode(),
                            new String(c.reason(), java.nio.charset.StandardCharsets.UTF_8));
                    stopWith(c.errorCode());
                    return;
                }
                default -> LOG.debug("Frame {} on connection (ignored)", frame.type());
            }
            if (isAckEliciting(frame)) {
                ackEliciting = true;
            }
        }
        if (ackEliciting) {
            maybeAck(space, fullPn);
        }
    }

    /**
     * CRYPTO feed: the handshake advances, and its output is emitted.
     * CRYPTO frames ride per-encryption-level flows with per-level
     * offsets (RFC 9001 §4) — this endpoint's first CRYPTO bytes at a
     * level start at offset 0 of that flow: the server's post-ServerHello
     * flight rides the HANDSHAKE flow at offset 0 (NOT after the
     * ServerHello in one global stream — aioquic's server emits exactly
     * the per-level form, CRYPTO offset 0 in the coalesced Handshake
     * packet), and the client's Finished rides the HANDSHAKE flow in a
     * Handshake packet (RFC 9001 §8.2).
     */
    private void onCryptoFrame(QuicFrame.Crypto c, QuicTlsHandshake.SecurityPhase phase) {
        var output = tls.accept(phase, c.offset(), c.data());
        if (role == QuicTlsHandshake.Role.SERVER) {
            if (!serverFlightSent && tls.cipherSuite() != null) {
                // The ClientHello was consumed: ServerHello (Initial keys,
                // INITIAL flow) + the post-ServerHello flight (Handshake
                // keys, HANDSHAKE flow at offset 0).
                serverFlightSent = true;
                emit(QuicPacketType.INITIAL, List.of(new QuicFrame.Crypto(0, tls.serverHelloFlight())));
                emit(QuicPacketType.HANDSHAKE, List.of(new QuicFrame.Crypto(0, tls.serverPostFlight())));
                myHandshakeOffset = tls.serverPostFlight().length;
            } else if (sentBySpace[QuicLossDetection.PacketNumberSpace.HANDSHAKE.ordinal()].size() > 0) {
                // A CRYPTO frame (a retransmitted ClientHello — the client's
                // PTO probe) while the post-ServerHello flight is still
                // unacked: the client may not have received it — retransmit
                // the same flow range (offset 0).
                emit(QuicPacketType.HANDSHAKE,
                        List.of(new QuicFrame.Crypto(0, tls.serverPostFlight())));
            }
        }
        if (output != null && output.data().length > 0) {
            // The client's Finished (HANDSHAKE flow, Handshake packet) or
            // the server's NewSessionTicket (1-RTT flow, 1-RTT packet).
            if (output.phase() == QuicTlsHandshake.SecurityPhase.ONE_RTT) {
                emit(QuicPacketType.ONE_RTT, List.of(new QuicFrame.Crypto(myOneRttOffset, output.data())));
                myOneRttOffset += output.data().length;
            } else {
                emit(QuicPacketType.HANDSHAKE, List.of(new QuicFrame.Crypto(myHandshakeOffset, output.data())));
                myHandshakeOffset += output.data().length;
            }
        }
        if (tls.phase() == QuicTlsHandshake.Phase.ESTABLISHED) {
            completeHandshake();
        }
    }

    /**
     * ACK processing: the acknowledged packets leave the sent registry
     * (congestion credit), the loss detector runs (RFC 9002 §6.1), and
     * lost packets are retransmitted.
     */
    private void onAckFrame(QuicFrame.Ack ack, QuicLossDetection.PacketNumberSpace space) {
        var tracked = sentBySpace[space.ordinal()];
        var ranges = expandAckRanges(ack);
        var acked = new HashSet<Long>();
        tracked.entrySet().removeIf(e -> {
            long pn = e.getKey();
            for (var r : ranges) {
                if (pn >= r[0] && pn <= r[1]) {
                    acked.add(pn);
                    congestion.onPacketAcked(e.getValue().bytes(), e.getValue().sentTimeNs());
                    return true;
                }
            }
            return false;
        });
        var lost = lossDetection.onAckReceived(space, ack.largestAck(), acked, ack.ackDelay());
        for (long pn : lost) {
            var sent = tracked.get(pn);
            if (sent == null) {
                continue;
            }
            tracked.remove(pn);
            congestion.onPacketLost(sent.bytes(), sent.sentTimeNs());
            if (!sent.frames().isEmpty()) {
                emit(typeOf(space), sent.frames());
            }
        }
        drainPendingData();
        wakeTimer();
    }

    /**
     * Expands the ACK range encoding to [lo, hi] pairs (first range has no
     * gap). RFC 9000 §19.3.1: "largest = previous_smallest - gap - 2" — the
     * encoded gap is one LOWER than the number of unacknowledged packets
     * between the ranges (a gap of 0 means exactly one unacknowledged
     * packet). Package-private so the golden vectors are pinned by test.
     */
    static List<long[]> expandAckRanges(QuicFrame.Ack ack) {
        var out = new ArrayList<long[]>();
        long pn = ack.largestAck();
        long lo = pn - ack.ackRanges().get(0).length();
        out.add(new long[]{lo, pn});
        for (int i = 1; i < ack.ackRanges().size(); i++) {
            var r = ack.ackRanges().get(i);
            long hi = lo - r.gap() - 2;
            lo = hi - r.length();
            out.add(new long[]{lo, hi});
        }
        return out;
    }

    /**
     * ACK generation: every packet number is remembered per space; a
     * packet carrying an unacked, larger number triggers an ACK frame
     * (the ranges merge the contiguous runs).
     */
    private void maybeAck(QuicLossDetection.PacketNumberSpace space, long pn) {
        var received = receivedBySpace[space.ordinal()];
        received.add(pn);
        if (pn <= largestAckedSent[space.ordinal()]) {
            return;
        }
        largestAckedSent[space.ordinal()] = pn;
        emit(typeOf(space), List.of(new QuicFrame.Ack(pn, 0, buildAckRanges(received), null)));
    }

    /**
     * Builds the (gap, length) pairs of an ACK frame from the set of
     * received packet numbers (descending order). Length is the range size
     * minus one ("smallest = largest - ack_range", RFC 9000 §19.3.1); the
     * gap for a range below the previous one is
     * {@code previous_smallest - largest - 2} (the inverse of
     * "largest = previous_smallest - gap - 2") — a gap of 0 means exactly
     * one unacknowledged packet between the ranges. Package-private so the
     * golden vectors are pinned by test.
     */
    static List<QuicFrame.AckRange> buildAckRanges(NavigableSet<Long> received) {
        var ranges = new ArrayList<QuicFrame.AckRange>();
        long hi = -1, lo = -1, prevLo = -1;
        for (long pn : received.descendingSet()) {
            if (hi < 0) {
                hi = pn;
                lo = pn;
                continue;
            }
            if (pn == lo - 1) {
                lo = pn; // extend the current range downward
                continue;
            }
            ranges.add(prevLo < 0 ? new QuicFrame.AckRange(0, hi - lo)
                    : new QuicFrame.AckRange(prevLo - hi - 2, hi - lo));
            prevLo = lo;
            hi = lo = pn;
        }
        if (hi >= 0) {
            ranges.add(prevLo < 0 ? new QuicFrame.AckRange(0, hi - lo)
                    : new QuicFrame.AckRange(prevLo - hi - 2, hi - lo));
        }
        return ranges;
    }

    /**
     * STREAM delivery with ordered reassembly: a segment is delivered
     * at its expected offset, parked until the gap fills when the
     * middle of a stream is lost (retransmission delivers the gap),
     * and fully-duplicate segments (retransmission of delivered data)
     * are dropped.
     */
    private void onStreamFrame(QuicFrame.Stream s) {
        long expected = streamNextOffset.getOrDefault(s.streamId(), 0L);
        if (s.offset() + s.data().length <= expected) {
            // Fully retransmitted — only a FIN is still actionable.
            if (s.fin()) {
                deliverFin(s.streamId());
            }
            return;
        }
        if (s.offset() > expected) {
            streamPending.computeIfAbsent(s.streamId(), k -> new TreeMap<>()).put(s.offset(), s);
            return;
        }
        // Overlap or contiguous: deliver the new tail.
        long skip = Math.max(0L, expected - s.offset());
        byte[] data = skip == 0 ? s.data() : Arrays.copyOfRange(s.data(), (int) skip, s.data().length);
        if (data.length > 0 && streamListener != null) {
            streamListener.accept(new StreamData(s.streamId(), expected, data, false));
        }
        streamNextOffset.put(s.streamId(), s.offset() + s.data().length);
        if (s.fin()) {
            deliverFin(s.streamId());
        }
        // Drain parked segments that are now contiguous.
        var pending = streamPending.get(s.streamId());
        if (pending != null) {
            long next = streamNextOffset.get(s.streamId());
            while (true) {
                var entry = pending.pollFirstEntry();
                if (entry == null) {
                    break; // the park set is exhausted
                }
                var parked = entry.getValue();
                if (parked.offset() != next) {
                    pending.put(parked.offset(), parked); // a gap precedes it: repark
                    break;
                }
                if (parked.data().length > 0 && streamListener != null) {
                    streamListener.accept(new StreamData(parked.streamId(), next, parked.data(), false));
                }
                next += parked.data().length;
                if (parked.fin()) {
                    deliverFin(parked.streamId());
                }
            }
            if (pending.isEmpty()) {
                streamPending.remove(s.streamId());
            }
            streamNextOffset.put(s.streamId(), next);
        }
    }

    private void deliverFin(long streamId) {
        if (streamListener != null) {
            streamListener.accept(new StreamData(streamId, streamNextOffset.getOrDefault(streamId, 0L),
                    new byte[0], true));
        }
    }

    // ------------------------------------------------------------------
    // Handshake completion
    // ------------------------------------------------------------------

    private void completeHandshake() {
        if (handshakeComplete) {
            return;
        }
        handshakeComplete = true;
        negotiatedAlpn = tls.alpnProtocol();
        var suite = tls.cipherSuite();
        negotiatedCipherSuite = suite != null ? suite.jdkName() : null;
        var peerTp = tls.peerTransportParameters();
        if (peerTp != null) {
            peerSettings = peerTp.asSettings();
        }
        if (role == QuicTlsHandshake.Role.SERVER) {
            // The client's Finished verified: signal the handshake done
            // (RFC 9000 §4.1.2) at the 1-RTT level.
            emit(QuicPacketType.ONE_RTT, List.of(new QuicFrame.HandshakeDone()));
        }
        LOG.info("QUIC handshake complete ({}): ALPN={}, cipher={}",
                role, negotiatedAlpn, negotiatedCipherSuite);
        if (handshakeCompleteListener != null) {
            handshakeCompleteListener.accept(this);
        }
    }

    // ------------------------------------------------------------------
    // Loss recovery / PTO timer driver (RFC 9002)
    // ------------------------------------------------------------------

    /**
     * The recovery virtual thread: parks until the next PTO deadline
     * and runs the loss-detection + probe tick; send/ACK activity
     * wakes it to re-evaluate. With nothing in flight it idles on
     * 1 ms slices (a wake-on-send keeps it snappy).
     */
    private void recoveryLoop() {
        while (open.get()) {
            long now, deadline;
            synchronized (this) {
                if (!open.get()) {
                    return;
                }
                now = clock.getAsLong();
                deadline = nextPtoDeadlineNs();
            }
            if (deadline <= 0) {
                LockSupport.parkNanos(1_000_000L); // idle: nothing in flight
                continue;
            }
            if (deadline > now) {
                LockSupport.parkNanos(deadline - now);
            }
            synchronized (this) {
                if (open.get()) {
                    tickLocked(clock.getAsLong());
                }
            }
        }
    }

    /**
     * One deterministic recovery tick at the given clock value — the
     * pin-test seam (package-private): runs time-threshold loss
     * detection in every space (retransmitting the lost packets) and
     * fires a probe in the OLDEST space with unacked data whose PTO
     * has expired (RFC 9002 §6.2 — exponential PTO backoff via
     * {@link QuicLossDetection#onPtoExpired()}).
     *
     * @param nowNs the monotonic nanosecond clock value
     */
    void tick(long nowNs) {
        synchronized (this) {
            tickLocked(nowNs);
        }
    }

    private void tickLocked(long nowNs) {
        // 1) Time-threshold loss detection (RFC 9002 §6.1) — retransmit.
        for (var space : QuicLossDetection.PacketNumberSpace.values()) {
            var lost = lossDetection.detectLostPackets(space);
            var tracked = sentBySpace[space.ordinal()];
            for (long pn : lost) {
                var sent = tracked.get(pn);
                if (sent == null) {
                    continue;
                }
                tracked.remove(pn);
                congestion.onPacketLost(sent.bytes(), sent.sentTimeNs());
                if (!sent.frames().isEmpty()) {
                    emit(typeOf(space), sent.frames());
                }
            }
        }
        // 2) Probe timeout (RFC 9002 §6.2): one probe, in the oldest
        // space with unacked data whose deadline passed.
        for (var space : QuicLossDetection.PacketNumberSpace.values()) {
            if (lossDetection.trackedPacketCount(space) == 0 || nowNs < ptoDeadlineNs(space)) {
                continue;
            }
            lossDetection.onPtoExpired();
            var oldest = sentBySpace[space.ordinal()].values().stream()
                    .min(Comparator.comparingLong(SentPacket::sentTimeNs)).orElse(null);
            if (oldest != null && !oldest.frames().isEmpty()) {
                emit(typeOf(space), oldest.frames());
            } else {
                emit(typeOf(space), List.of(new QuicFrame.Ping()));
            }
            break;
        }
    }

    /**
     * The PTO deadline of a space (RFC 9002 §6.2): the oldest
     * unacked packet's send time + PTO (already backoff-scaled).
     * Zero when the space has nothing in flight.
     */
    private long ptoDeadlineNs(QuicLossDetection.PacketNumberSpace space) {
        if (lossDetection.trackedPacketCount(space) == 0) {
            return 0;
        }
        long oldest = sentBySpace[space.ordinal()].values().stream()
                .mapToLong(SentPacket::sentTimeNs).min().orElse(clock.getAsLong());
        long ptoMs = lossDetection.computePto(peerMaxAckDelayMs());
        return oldest + ptoMs * 1_000_000L;
    }

    private long nextPtoDeadlineNs() {
        long min = Long.MAX_VALUE;
        for (var space : QuicLossDetection.PacketNumberSpace.values()) {
            long d = ptoDeadlineNs(space);
            if (d > 0 && d < min) {
                min = d;
            }
        }
        return min == Long.MAX_VALUE ? 0 : min;
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    /** The negotiated ALPN protocol (after the handshake). */
    public String negotiatedAlpn() {
        return negotiatedAlpn;
    }

    /** The negotiated cipher suite name (after the handshake). */
    public String negotiatedCipherSuite() {
        return negotiatedCipherSuite;
    }

    /** The peer's transport parameters as settings (after the handshake). */
    public QuicSettings peerSettings() {
        return peerSettings;
    }

    /** Whether the TLS handshake completed. */
    public boolean handshakeComplete() {
        return handshakeComplete;
    }

    /** The client's original destination CID. */
    public byte[] originalDcid() {
        return originalDcid.clone();
    }

    /** The local (source) connection ID. */
    public byte[] localScid() {
        return localScid.clone();
    }

    /** The peer's source CID (after the first long packet). */
    public byte[] peerScid() {
        var peer = peerScid;
        return peer == null ? null : peer.clone();
    }

    /** The peer's current socket address. */
    public SocketAddress peerAddress() {
        return peerAddress;
    }

    /** The endpoint role. */
    public QuicTlsHandshake.Role role() {
        return role;
    }

    /** The self-contained TLS handshake driver (observability for tests). */
    public QuicTlsHandshake tls() {
        return tls;
    }

    /** The RFC 9002 loss detector (observability for tests). */
    public QuicLossDetection lossDetection() {
        return lossDetection;
    }

    /** The congestion controller (observability for tests). */
    public QuicCongestionController congestion() {
        return congestion;
    }

    /** The peer's maximum ACK delay in milliseconds (25 ms before the peer parameters arrive). */
    public long peerMaxAckDelayMs() {
        var peer = peerSettings;
        return peer != null ? peer.maxAckDelay() : 25;
    }

    /** Sets the stream-data listener (delivered on the feeding thread). */
    public void setStreamListener(Consumer<StreamData> listener) {
        this.streamListener = listener;
    }

    /** Sets the handshake-completion listener. */
    public void setOnHandshakeComplete(Consumer<QuicUdpEndpoint> listener) {
        this.handshakeCompleteListener = listener;
    }

    /** Sets the close listener (the raw transport error code). */
    public void setOnClose(Consumer<Long> listener) {
        this.closeListener = listener;
    }

    /** Wakes the recovery thread (it re-evaluates its deadline). */
    private void wakeTimer() {
        var t = timerThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    // ------------------------------------------------------------------
    // Package-private test seams (deterministic pin tests)
    // ------------------------------------------------------------------

    /**
     * Test seam: runs the ACK processing of a single-range ACK
     * (0..largestAcked) in the given space — pins the congestion drain
     * and retransmission branches without a live peer.
     */
    void injectAckForTest(QuicLossDetection.PacketNumberSpace space, long largestAcked) {
        synchronized (this) {
            onAckFrame(new QuicFrame.Ack(largestAcked, 0,
                    List.of(new QuicFrame.AckRange(0, largestAcked)), null), space);
        }
    }

    /**
     * Test seam: feeds one decoded STREAM frame to the reassembly —
     * pins the out-of-order/duplicate/fin branches without protection.
     */
    void injectStreamFrameForTest(QuicFrame.Stream frame) {
        synchronized (this) {
            onStreamFrame(frame);
        }
    }

    /** Test seam: the number of queued (congestion-blocked) frame batches. */
    int pendingDataSize() {
        synchronized (this) {
            return pendingData.size();
        }
    }

    /** Test seam: the number of sent packets retained in a space. */
    int sentPacketCount(QuicLossDetection.PacketNumberSpace space) {
        synchronized (this) {
            return sentBySpace[space.ordinal()].size();
        }
    }
}
