package ssg.legoflow.http3.quic;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * QUIC frames as defined in RFC 9000 §19.
 *
 * <p>A sealed hierarchy with one record per frame family. Each record
 * carries exactly the fields its wire format has, so the codec (and any
 * consumer) can pattern-match on the frame without testing for absent
 * fields. Byte-sequence fields (stream data, CRYPTO data, tokens,
 * connection IDs, reasons) are represented as {@code byte[]}; they are
 * compared by content at the test boundary, not by record identity.</p>
 *
 * <p>STREAM frames encode their flags in the low three bits of the type
 * value (0x08..0x0f: OFF=0x04, LEN=0x02, FIN=0x01); the {@link QuicFrameType}
 * registry reports the base code 0x08 and the codec derives the flag bits
 * from the record's fields.</p>
 *
 * @since 0.1.0
 */
public sealed interface QuicFrame {

    /**
     * The frame type (wire type-code registry entry).
     *
     * @return the {@link QuicFrameType}
     */
    QuicFrameType type();

    /**
     * ACK range pair (RFC 9000 §19.3.1). {@code gap} is the encoded gap
     * value — the number of unacknowledged packets between this range and
     * the preceding one is {@code gap + 1} (the encoded value is one
     * lower); {@code length} is the range size minus one, so the range
     * covers {@code length + 1} acknowledged packets.
     */
    record AckRange(long gap, long length) {
    }

    /** ECN counts reported by an ACK frame of type 0x03 (RFC 9000 §19.3.2). */
    record EcnCounts(long ect0, long ect1, long ce) {
    }

    // ── frames with no content (RFC 9000 §19.1, §19.2, §19.20) ──

    /** PADDING frame — a single type byte, no content. */
    record Padding() implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.PADDING;
        }
    }

    /** PING frame — no content. */
    record Ping() implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.PING;
        }
    }

    /** HANDSHAKE_DONE frame — no content, server to client only. */
    record HandshakeDone() implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.HANDSHAKE_DONE;
        }
    }

    // ── acknowledgement (RFC 9000 §19.3) ──

    /**
     * ACK frame. {@code ackRanges} holds one entry per acknowledged range in
     * descending order; the first entry's gap is 0 (the First ACK Range has
     * no gap field). {@code ecnCounts} is non-null for type 0x03, which then
     * carries the three ECN varints after the ranges.
     */
    record Ack(long largestAck, long ackDelay, List<AckRange> ackRanges, EcnCounts ecnCounts) implements QuicFrame {
        public Ack {
            ackRanges = List.copyOf(ackRanges);
        }

        @Override
        public QuicFrameType type() {
            return ecnCounts == null ? QuicFrameType.ACK : QuicFrameType.ACK_ECN;
        }
    }

    // ── stream control (RFC 9000 §19.4, §19.5) ──

    /** RESET_STREAM frame. */
    record ResetStream(long streamId, long errorCode, long finalSize) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.RESET_STREAM;
        }
    }

    /** STOP_SENDING frame. */
    record StopSending(long streamId, long errorCode) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.STOP_SENDING;
        }
    }

    /** CRYPTO frame — cryptographic handshake data at the given offset (no FIN). */
    record Crypto(long offset, byte[] data) implements QuicFrame {
        public Crypto {
            data = data == null ? new byte[0] : data.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.CRYPTO;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Crypto c && offset == c.offset() && Arrays.equals(data, c.data());
        }

        @Override
        public int hashCode() {
            return Objects.hash(offset, Arrays.hashCode(data));
        }
    }

    // ── stream data and tokens (RFC 9000 §19.7, §19.8) ──

    /** NEW_TOKEN frame — token for a future connection attempt. */
    record NewToken(byte[] token) implements QuicFrame {
        public NewToken {
            token = token == null ? new byte[0] : token.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.NEW_TOKEN;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof NewToken t && Arrays.equals(token, t.token());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(token);
        }
    }

    /**
     * STREAM frame. {@code data} is the stream data (empty for a FIN-only
     * frame); {@code offset} is 0 when the OFF flag is omitted. The codec
     * always emits the LEN flag (the length is known at encode time) and
     * emits the OFF flag only when {@code offset > 0}.
     */
    record Stream(long streamId, long offset, byte[] data, boolean fin) implements QuicFrame {
        public Stream {
            data = data == null ? new byte[0] : data.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.STREAM;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Stream s
                    && streamId == s.streamId()
                    && offset == s.offset()
                    && fin == s.fin()
                    && Arrays.equals(data, s.data());
        }

        @Override
        public int hashCode() {
            return Objects.hash(streamId, offset, fin, Arrays.hashCode(data));
        }
    }

    // ── flow control (RFC 9000 §19.9 – §19.14) ──

    /** MAX_DATA frame. */
    record MaxData(long maximumData) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.MAX_DATA;
        }
    }

    /** MAX_STREAM_DATA frame. */
    record MaxStreamData(long streamId, long maximumStreamData) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.MAX_STREAM_DATA;
        }
    }

    /**
     * MAX_STREAMS frame. The stream type is encoded in the frame type code:
     * 0x12 bidirectional, 0x13 unidirectional (RFC 9000 §19.11).
     */
    record MaxStreams(boolean unidirectional, long maximumStreams) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return unidirectional ? QuicFrameType.MAX_STREAMS_UNI : QuicFrameType.MAX_STREAMS_BIDI;
        }
    }

    /** DATA_BLOCKED frame. */
    record DataBlocked(long maximumData) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.DATA_BLOCKED;
        }
    }

    /** STREAM_DATA_BLOCKED frame. */
    record StreamDataBlocked(long streamId, long maximumStreamData) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.STREAM_DATA_BLOCKED;
        }
    }

    /**
     * STREAMS_BLOCKED frame. The stream type is encoded in the frame type
     * code: 0x16 bidirectional, 0x17 unidirectional (RFC 9000 §19.14).
     */
    record StreamsBlocked(boolean unidirectional, long maximumStreams) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return unidirectional ? QuicFrameType.STREAMS_BLOCKED_UNI : QuicFrameType.STREAMS_BLOCKED_BIDI;
        }
    }

    // ── connection IDs and paths (RFC 9000 §19.15 – §19.18) ──

    /** NEW_CONNECTION_ID frame. {@code statelessResetToken} is 16 bytes. */
    record NewConnectionId(long sequenceNumber, long retirePriorTo, byte[] connectionId,
                           byte[] statelessResetToken) implements QuicFrame {
        public NewConnectionId {
            connectionId = connectionId == null ? new byte[0] : connectionId.clone();
            statelessResetToken = statelessResetToken == null ? new byte[0] : statelessResetToken.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.NEW_CONNECTION_ID;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof NewConnectionId n
                    && sequenceNumber == n.sequenceNumber()
                    && retirePriorTo == n.retirePriorTo()
                    && Arrays.equals(connectionId, n.connectionId())
                    && Arrays.equals(statelessResetToken, n.statelessResetToken());
        }

        @Override
        public int hashCode() {
            return Objects.hash(sequenceNumber, retirePriorTo,
                    Arrays.hashCode(connectionId), Arrays.hashCode(statelessResetToken));
        }
    }

    /** RETIRE_CONNECTION_ID frame. */
    record RetireConnectionId(long sequenceNumber) implements QuicFrame {
        @Override
        public QuicFrameType type() {
            return QuicFrameType.RETIRE_CONNECTION_ID;
        }
    }

    /** PATH_CHALLENGE frame — 8 bytes of data. */
    record PathChallenge(byte[] data) implements QuicFrame {
        public PathChallenge {
            data = data == null ? new byte[0] : data.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.PATH_CHALLENGE;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof PathChallenge c && Arrays.equals(data, c.data());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(data);
        }
    }

    /** PATH_RESPONSE frame — 8 bytes of data echoing the challenge. */
    record PathResponse(byte[] data) implements QuicFrame {
        public PathResponse {
            data = data == null ? new byte[0] : data.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.PATH_RESPONSE;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof PathResponse p && Arrays.equals(data, p.data());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(data);
        }
    }

    // ── connection closure (RFC 9000 §19.19) ──

    /**
     * CONNECTION_CLOSE frame (type 0x1c) — QUIC-layer error.
     * {@code frameType} is the triggering frame type, 0 when unknown.
     */
    record ConnectionClose(long errorCode, long frameType, byte[] reason) implements QuicFrame {
        public ConnectionClose {
            reason = reason == null ? new byte[0] : reason.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.CONNECTION_CLOSE;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ConnectionClose c
                    && errorCode == c.errorCode()
                    && frameType == c.frameType()
                    && Arrays.equals(reason, c.reason());
        }

        @Override
        public int hashCode() {
            return Objects.hash(errorCode, frameType, Arrays.hashCode(reason));
        }
    }

    /**
     * CONNECTION_CLOSE frame (type 0x1d) — application-layer error; the wire
     * format omits the frame type field and is only valid in 0-RTT/1-RTT
     * packets.
     */
    record ConnectionCloseApp(long errorCode, byte[] reason) implements QuicFrame {
        public ConnectionCloseApp {
            reason = reason == null ? new byte[0] : reason.clone();
        }

        @Override
        public QuicFrameType type() {
            return QuicFrameType.CONNECTION_CLOSE_APP;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ConnectionCloseApp c
                    && errorCode == c.errorCode()
                    && Arrays.equals(reason, c.reason());
        }

        @Override
        public int hashCode() {
            return Objects.hash(errorCode, Arrays.hashCode(reason));
        }
    }
}
