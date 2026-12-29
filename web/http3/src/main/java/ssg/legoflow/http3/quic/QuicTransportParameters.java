package ssg.legoflow.http3.quic;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * QUIC transport parameters wire codec (RFC 9000 §18).
 *
 * <p>Transport parameters are exchanged inside the TLS handshake in the
 * {@code quic_transport_parameters} extension (type 0x39, RFC 9001
 * §8.2): the client carries them in the ClientHello, the server in
 * EncryptedExtensions. The extension content is a sequence of
 * {@code (identifier, length, value)} tuples, each identifier and
 * length a variable-length integer (RFC 9000 §16/§18.2). Unknown
 * identifiers are skipped by their length, which is what makes the
 * codec forward-compatible.</p>
 *
 * <p>Integer-valued parameters (max_idle_timeout, max_udp_payload_size,
 * the initial_max_* limits, ack_delay_exponent, max_ack_delay,
 * active_connection_id_limit) are variable-length integers; byte-string
 * parameters (connection IDs, stateless_reset_token) are opaque;
 * disable_active_migration has an empty value.</p>
 *
 * @since 0.1.0
 */
public final class QuicTransportParameters {

    // Parameter IDs, RFC 9000 §18.2 / Table 6.
    public static final int ORIGINAL_DESTINATION_CONNECTION_ID = 0x00;
    public static final int MAX_IDLE_TIMEOUT = 0x01;
    public static final int STATELESS_RESET_TOKEN = 0x02;
    public static final int MAX_UDP_PAYLOAD_SIZE = 0x03;
    public static final int INITIAL_MAX_DATA = 0x04;
    public static final int INITIAL_MAX_STREAM_DATA_BIDI_LOCAL = 0x05;
    public static final int INITIAL_MAX_STREAM_DATA_BIDI_REMOTE = 0x06;
    public static final int INITIAL_MAX_STREAM_DATA_UNI = 0x07;
    public static final int INITIAL_MAX_STREAMS_BIDI = 0x08;
    public static final int INITIAL_MAX_STREAMS_UNI = 0x09;
    public static final int ACK_DELAY_EXPONENT = 0x0a;
    public static final int MAX_ACK_DELAY = 0x0b;
    public static final int DISABLE_ACTIVE_MIGRATION = 0x0c;
    public static final int PREFERRED_ADDRESS = 0x0d;
    public static final int ACTIVE_CONNECTION_ID_LIMIT = 0x0e;
    public static final int INITIAL_SOURCE_CONNECTION_ID = 0x0f;
    public static final int RETRY_SOURCE_CONNECTION_ID = 0x10;
    // 0x11 and above are post-RFC 9000 extension parameters — 0x11 is
    // version_information (RFC 9368), which real clients advertise
    // unconditionally. An endpoint MUST ignore parameters it does not
    // support (RFC 9000 §7.4.2): they are NOT server-only and must never
    // be rejected (the C6b interop stall was rejecting them).

    private QuicTransportParameters() {
    }

    /**
     * Encodes the transport parameters for one endpoint.
     *
     * <p>The integer limits come from {@code settings}; the connection
     * identity fields are supplied separately because they depend on
     * the connection IDs chosen by the transport layer. Servers MUST
     * include {@code original_destination_connection_id}
     * (RFC 9000 §4.2.1); clients MUST NOT include any server-only
     * parameter (RFC 9000 §18.2).</p>
     *
     * @param settings                 the negotiated limits (non-null)
     * @param server                   true for server-side parameters
     * @param originalDcid             the client's initial destination CID (server mode, may be null for tests)
     * @param initialScid              the sender's initial source CID (may be null)
     * @param statelessResetToken      16-byte token (may be null to omit)
     * @return the encoded transport parameters byte string
     */
    public static byte[] encode(
            QuicSettings settings,
            boolean server,
            byte[] originalDcid,
            byte[] initialScid,
            byte[] statelessResetToken) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer varints = ByteBuffer.allocate(64);

        if (server && originalDcid != null) {
            writeOpaque(out, ORIGINAL_DESTINATION_CONNECTION_ID, originalDcid);
        }
        writeInt(out, MAX_IDLE_TIMEOUT, settings.maxIdleTimeout(), varints);
        if (statelessResetToken != null) {
            writeOpaque(out, STATELESS_RESET_TOKEN, statelessResetToken);
        }
        writeInt(out, MAX_UDP_PAYLOAD_SIZE, settings.maxUdpPayloadSize(), varints);
        writeInt(out, INITIAL_MAX_DATA, settings.initialMaxData(), varints);
        writeInt(out, INITIAL_MAX_STREAM_DATA_BIDI_LOCAL, settings.initialMaxStreamDataBidiLocal(), varints);
        writeInt(out, INITIAL_MAX_STREAM_DATA_BIDI_REMOTE, settings.initialMaxStreamDataBidiRemote(), varints);
        writeInt(out, INITIAL_MAX_STREAM_DATA_UNI, settings.initialMaxStreamDataUni(), varints);
        writeInt(out, INITIAL_MAX_STREAMS_BIDI, settings.initialMaxStreamsBidi(), varints);
        // RFC 9000 §18.2: an ABSENT initial_max_streams_uni means the peer
        // cannot open ANY unidirectional stream until a MAX_STREAMS frame
        // arrives ("If this parameter is absent or zero, the peer cannot
        // open unidirectional streams"). For HTTP/3 that fatal: the peer's
        // control stream (RFC 9114 §4.1) is a uni stream, and go-quic opens
        // it BEFORE accepting request streams — a client that omits the
        // parameter makes the peer's request handling block forever (the
        // C6b silent stall: caddy ACKed every packet and dispatched none).
        // Write it in BOTH roles; an explicit 0 means "none".
        writeInt(out, INITIAL_MAX_STREAMS_UNI, settings.initialMaxStreamsUni(), varints);
        writeInt(out, ACK_DELAY_EXPONENT, settings.ackDelayExponent(), varints);
        writeInt(out, MAX_ACK_DELAY, settings.maxAckDelay(), varints);
        if (settings.disableActiveMigration()) {
            writeEmpty(out, DISABLE_ACTIVE_MIGRATION);
        }
        writeInt(out, ACTIVE_CONNECTION_ID_LIMIT, settings.activeConnectionIdLimit(), varints);
        if (initialScid != null) {
            writeOpaque(out, INITIAL_SOURCE_CONNECTION_ID, initialScid);
        }

        return out.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream out, int id, long value, ByteBuffer varints) {
        varints.clear();
        QuicPacketCodec.encodeVarInt(varints, value);
        byte[] encoded = new byte[varints.position()];
        varints.position(0);
        varints.get(encoded);
        writeTuple(out, id, encoded);
    }

    private static void writeOpaque(ByteArrayOutputStream out, int id, byte[] value) {
        writeTuple(out, id, value);
    }

    private static void writeEmpty(ByteArrayOutputStream out, int id) {
        writeTuple(out, id, new byte[0]);
    }

    private static void writeTuple(ByteArrayOutputStream out, int id, byte[] value) {
        byte[] idBytes = varintValue(id);
        byte[] lenBytes = varintValue(value.length);
        out.write(idBytes, 0, idBytes.length);
        out.write(lenBytes, 0, lenBytes.length);
        out.write(value, 0, value.length);
    }

    private static byte[] varintValue(long value) {
        ByteBuffer buf = ByteBuffer.allocate(8);
        QuicPacketCodec.encodeVarInt(buf, value);
        byte[] out = new byte[buf.position()];
        buf.position(0);
        buf.get(out);
        return out;
    }

    /**
     * The decoded transport parameters: raw per-ID values plus typed
     * accessors that apply the RFC 9000 §18.2 defaults (absent
     * parameters take their documented default; an absent
     * initial_max_* flow-control limit means a limit of 0).
     *
     * @param originalDcid the client's initial destination CID (server-only parameter)
     * @param initialScid  the sender's initial source CID
     * @param retryScid    the server's retry source CID (server-only parameter)
     * @param statelessResetToken the 16-byte stateless reset token
     * @param maxIdleTimeoutMs    the max idle timeout in milliseconds (0 = disabled)
     * @param maxUdpPayloadSize   the maximum UDP payload size (default 65527)
     * @param initialMaxData      the initial connection-level flow limit (0 if absent)
     * @param initialMaxStreamDataBidiLocal the initial stream limit (0 if absent)
     * @param initialMaxStreamDataBidiRemote the initial stream limit (0 if absent)
     * @param initialMaxStreamDataUni the initial stream limit (0 if absent)
     * @param initialMaxStreamsBidi the initial stream concurrency limit (0 if absent)
     * @param initialMaxStreamsUni the initial stream concurrency limit (0 if absent)
     * @param ackDelayExponent    the ACK delay exponent (default 3)
     * @param maxAckDelayMs       the maximum ACK delay in milliseconds (default 25)
     * @param disableActiveMigration whether the peer disabled active migration
     * @param activeConnectionIdLimit the peer's active CID limit (default 2)
     * @param raw the raw per-ID byte values (untyped access, e.g. preferred_address)
     */
    public record Decoded(
            byte[] originalDcid,
            byte[] initialScid,
            byte[] retryScid,
            byte[] statelessResetToken,
            long maxIdleTimeoutMs,
            int maxUdpPayloadSize,
            long initialMaxData,
            long initialMaxStreamDataBidiLocal,
            long initialMaxStreamDataBidiRemote,
            long initialMaxStreamDataUni,
            long initialMaxStreamsBidi,
            long initialMaxStreamsUni,
            int ackDelayExponent,
            long maxAckDelayMs,
            boolean disableActiveMigration,
            int activeConnectionIdLimit,
            Map<Integer, byte[]> raw) {

        /**
         * Checks the client-side MUST-NOT list (RFC 9000 §18.2):
         * "A client MUST NOT include any server-only transport parameter:
         * original_destination_connection_id, preferred_address,
         * retry_source_connection_id, or stateless_reset_token. A server
         * MUST treat receipt of any of these transport parameters as a
         * connection error of type TRANSPORT_PARAMETER_ERROR."
         *
         * <p>Extension parameters newer than RFC 9000 are deliberately
         * NOT in this list — 0x11 version_information (RFC 9368) is
         * advertised unconditionally by real clients and MUST be ignored,
         * not rejected (RFC 9000 §7.4.2). The C6b interop stall was this
         * check keyed on 0x11 under a fabricated parameter name
         * (STATELESS_RESET_TOKEN_CLIENT — no such parameter exists),
         * closing every real client at the first flight.</p>
         *
         * @param decoded the decoded client parameters
         * @throws QuicTlsException carrying TRANSPORT_PARAMETER_ERROR (0x08) if a client sent a server-only parameter
         */
        public static void checkNotServerOnly(Decoded decoded) {
            if (decoded.originalDcid() != null
                    || decoded.retryScid() != null
                    || decoded.statelessResetToken() != null
                    || decoded.raw().containsKey(PREFERRED_ADDRESS)) {
                throw QuicTlsException.quicCode(
                        QuicErrorCode.TRANSPORT_PARAMETER_ERROR.code(),
                        "Client sent server-only transport parameter (RFC 9000 §18.2)");
            }
        }

        /**
         * Maps this decode result onto the {@link QuicSettings} view of
         * the peer's limits (the flow-control and stream limits a
         * connection must honour for data the peer sends).
         *
         * @return the peer's effective settings
         */
        public QuicSettings asSettings() {
            return new QuicSettings(
                    maxIdleTimeoutMs,
                    maxUdpPayloadSize,
                    initialMaxData,
                    initialMaxStreamDataBidiLocal,
                    initialMaxStreamDataBidiRemote,
                    initialMaxStreamDataUni,
                    initialMaxStreamsBidi,
                    initialMaxStreamsUni,
                    ackDelayExponent,
                    (int) maxAckDelayMs,
                    disableActiveMigration,
                    activeConnectionIdLimit);
        }
    }

    /**
     * Decodes the transport parameters byte string.
     *
     * @param bytes the extension content (may be empty — all defaults apply)
     * @return the decoded parameters
     * @throws QuicTlsException on a malformed or truncated encoding
     */
    public static Decoded decode(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        Map<Integer, byte[]> raw = new LinkedHashMap<>();
        while (buf.hasRemaining()) {
            if (buf.remaining() < 2) {
                throw new QuicTlsException("Truncated transport parameter: " + buf.remaining() + " bytes left");
            }
            int id = (int) QuicPacketCodec.decodeVarInt(buf);
            int len = (int) QuicPacketCodec.decodeVarInt(buf);
            if (buf.remaining() < len) {
                throw new QuicTlsException("Truncated transport parameter 0x"
                        + Integer.toHexString(id) + ": " + len + " bytes declared, " + buf.remaining() + " left");
            }
            byte[] value = new byte[len];
            buf.get(value);
            raw.put(id, value);
        }
        return new Decoded(
                raw.get(ORIGINAL_DESTINATION_CONNECTION_ID),
                raw.get(INITIAL_SOURCE_CONNECTION_ID),
                raw.get(RETRY_SOURCE_CONNECTION_ID),
                raw.get(STATELESS_RESET_TOKEN),
                longParam(raw, MAX_IDLE_TIMEOUT, 0),
                (int) longParam(raw, MAX_UDP_PAYLOAD_SIZE, 65527),
                longParam(raw, INITIAL_MAX_DATA, 0),
                longParam(raw, INITIAL_MAX_STREAM_DATA_BIDI_LOCAL, 0),
                longParam(raw, INITIAL_MAX_STREAM_DATA_BIDI_REMOTE, 0),
                longParam(raw, INITIAL_MAX_STREAM_DATA_UNI, 0),
                longParam(raw, INITIAL_MAX_STREAMS_BIDI, 0),
                longParam(raw, INITIAL_MAX_STREAMS_UNI, 0),
                (int) longParam(raw, ACK_DELAY_EXPONENT, 3),
                longParam(raw, MAX_ACK_DELAY, 25),
                raw.containsKey(DISABLE_ACTIVE_MIGRATION),
                (int) longParam(raw, ACTIVE_CONNECTION_ID_LIMIT, 2),
                raw);
    }

    private static long longParam(Map<Integer, byte[]> raw, int id, long defaultValue) {
        byte[] value = raw.get(id);
        if (value == null) {
            return defaultValue;
        }
        if (value.length == 0) {
            return 0;
        }
        return QuicPacketCodec.decodeVarInt(ByteBuffer.wrap(value));
    }
}
