package ssg.legoflow.http3.quic;

import ssg.legoflow.blocks.AbstractDataFilter;
import ssg.legoflow.blocks.Context;
import java.nio.ByteBuffer;
import ssg.legoflow.service.util.BufferPool;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Codec for encoding and decoding QUIC version 1 (RFC 9000) packets.
 *
 * <p>Long header packets (RFC 9000 §17.2): byte 0 carries Header Form
 * (0x80), Fixed Bit (0x40), the Long Packet Type in mask 0x30
 * (0=Initial, 1=0-RTT, 2=Handshake, 3=Retry), and the type-specific bits
 * (Packet Number Length, mask 0x03). Initial, 0-RTT and Handshake packets
 * carry a Length field (variable-length integer per §16, conservatively
 * encoded in 2 or 4 bytes with the most-significant bits set — the form
 * of the RFC 9001 A.2/A.3 example packets) covering the Packet Number and
 * the protected Payload — the frame region PLUS the 16-byte AEAD tag
 * (RFC 9000 §12.2: "the length includes both the Packet Number and
 * Payload fields, both of which are confidentiality protected"), then the
 * frames.
 * The Retry packet carries no Length and no Packet Number; its Retry Token
 * extends to the 16-byte Retry Integrity Tag at the end of the datagram
 * (§17.2.5). The Version Negotiation packet (version field 0, §17.2.1)
 * carries the echoed connection IDs and a list of 32-bit supported
 * versions. Connection IDs are 0..20 bytes (2040 for VN) and the
 * Source Connection ID is carried explicitly.</p>
 *
 * <p>Short header 1-RTT packets (RFC 9000 §17.3.1): byte 0 carries Fixed
 * Bit, Spin Bit, Reserved Bits, Key Phase and Packet Number Length; the
 * Destination Connection ID follows without a length byte (its length is
 * known from the peer), then Packet Number and frames. Spin, reserved and
 * key-phase bits are emitted as zero; packet and header protection
 * (RFC 9001 §5) rewrites those bits and is applied by the protection
 * layer, not this codec.</p>
 *
 * <p>Frames are encoded and decoded per frame family exactly as laid out
 * in RFC 9000 §19; STREAM frames set the OFF/LEN/FIN flags in the low
 * three bits of the type value (0x08..0x0f, §19.8).</p>
 *
 * <p>{@code doFilter} is a pass-through seam: the DataFilter pipeline
 * carries opaque byte buffers, while packet processing happens through
 * {@link #encodePacket(QuicPacket)} and {@link #decodePacket(ByteBuffer)},
 * which the transport adapters invoke.</p>
 *
 * <p>Variable-length integer encoding follows RFC 9000 section 16:
 * values 0–63 use 1 byte, 64–16383 use 2 bytes,
 * 16384–1073741823 use 4 bytes, and larger values use 8 bytes.</p>
 *
 * @since 0.1.0
 */
public class QuicPacketCodec extends AbstractDataFilter<ByteBuffer> {

    /** QUIC version 1 as defined in RFC 9000. */
    public static final int QUIC_VERSION_1 = 0x00000001;

    private static final int LONG_HEADER_FLAG = 0x80;
    private static final int FIXED_BIT = 0x40;
    private static final int MAX_CID_LENGTH = 20;
    private static final int MAX_VN_CID_LENGTH = 2040;
    private static final int RETRY_TAG_LENGTH = 16;
    private static final int PATH_DATA_LENGTH = 8;
    private static final int STREAM_TYPE_BASE = 0x08;
    private static final int STREAM_FLAG_OFF = 0x04;
    private static final int STREAM_FLAG_LEN = 0x02;
    private static final int STREAM_FLAG_FIN = 0x01;

    private final Mode mode;
    private int shortHeaderCidLength = 8;

    /**
     * Codec operating mode.
     *
     * @since 0.1.0
     */
    public enum Mode {
        /** Encode QUIC packets into wire format. */
        ENCODE,
        /** Decode wire format into QUIC packets. */
        DECODE
    }

    /**
     * Creates a new codec in the specified mode.
     *
     * @param mode the operating mode (encode or decode)
     * @since 0.1.0
     */
    public QuicPacketCodec(Mode mode) {
        super(ByteBuffer.class);
        this.mode = mode;
    }

    /**
     * Sets the Destination Connection ID length expected in short header
     * (1-RTT) packets. The short header carries no length byte, so the
     * decoder must know the length of the peer's connection ID; the
     * connection layer sets this once the peer CID is known.
     *
     * @param length the expected CID length in bytes (0..20)
     * @since 0.1.0
     */
    public void setShortHeaderCidLength(int length) {
        if (length < 0 || length > MAX_CID_LENGTH) {
            throw new IllegalArgumentException("Short header CID length out of range: " + length);
        }
        this.shortHeaderCidLength = length;
    }

    /**
     * Pass-through seam for the DataFilter pipeline. The pipeline carries
     * opaque byte buffers; QUIC packet processing happens through
     * {@link #encodePacket(QuicPacket)} / {@link #decodePacket(ByteBuffer)}.
     *
     * @param ctx  the filter context
     * @param data the input buffers
     * @return the input buffers unchanged
     * @since 0.1.0
     */
    @Override
    @SuppressWarnings("unchecked")
    protected ByteBuffer[] doFilter(Context ctx, ByteBuffer... data) {
        return data;
    }

    /**
     * Encodes a {@link QuicPacket} into its wire-format representation.
     *
     * <p>Long-header packets (Initial, Handshake, 0-RTT, Retry, Version
     * Negotiation) include the version, connection IDs, and — for Initial,
     * 0-RTT and Handshake — the packet number. Short-header packets (1-RTT)
     * omit the version and carry the Destination Connection ID without a
     * length byte.</p>
     *
     * @param packet the packet to encode
     * @return a {@link ByteBuffer} containing the encoded packet
     * @since 0.1.0
     */
    public ByteBuffer encodePacket(QuicPacket packet) {
        return switch (packet.type()) {
            case INITIAL, ZERO_RTT, HANDSHAKE -> ByteBuffer.wrap(encodeLong(packet).packet());
            case RETRY -> encodeRetry(packet);
            case VERSION_NEGOTIATION -> encodeVersionNegotiation(packet);
            case ONE_RTT -> ByteBuffer.wrap(encodeOneRtt(packet).packet());
        };
    }

    /**
     * An encoded packet with the header geometry the packet-protection
     * layer needs (RFC 9001 §5): the unprotected packet split into the
     * header (the AAD) and the payload, and the packet-number field's
     * offset and length within the header (the sample is taken from the
     * ciphertext at {@code pnOffset + 4}).
     *
     * @param packet       the full unprotected packet: header ‖ payload
     * @param headerLength the header length in bytes
     * @param pnOffset     the packet-number byte offset within the header
     * @param pnLength     the packet-number length in bytes (1-4)
     */
    public record EncodedPacket(byte[] packet, int headerLength, int pnOffset, int pnLength) {
        /** The header region (the protection AAD). */
        public byte[] header() {
            return Arrays.copyOfRange(packet, 0, headerLength);
        }

        /** The payload region (the frames, after the packet number). */
        public byte[] payload() {
            return Arrays.copyOfRange(packet, headerLength, packet.length);
        }
    }

    /**
     * Encodes a protectable packet (Initial, Handshake, 0-RTT or 1-RTT)
     * and reports its protection geometry. Retry and Version
     * Negotiation packets carry no packet number and are not protectable
     * in this sense — they throw.
     *
     * @param packet the packet to encode
     * @return the encoded packet plus its header geometry
     * @throws IllegalArgumentException if the type is not protectable
     * @since 0.3.0
     */
    public EncodedPacket encodePacketMeta(QuicPacket packet) {
        return switch (packet.type()) {
            case INITIAL, ZERO_RTT, HANDSHAKE -> encodeLong(packet);
            case ONE_RTT -> encodeOneRtt(packet);
            case RETRY, VERSION_NEGOTIATION -> throw new IllegalArgumentException(
                    "Type " + packet.type() + " carries no packet number and is not protectable");
        };
    }

    /**
     * Decodes a wire-format {@link ByteBuffer} into a {@link QuicPacket}.
     *
     * <p>Inspects the first byte to determine whether the packet uses a
     * long or short header, then delegates to the appropriate decoder.
     * A zero Fixed Bit, a connection ID longer than 20 bytes (2040 for
     * Version Negotiation), or a truncated field is a protocol violation
     * and raises {@link IllegalArgumentException}.</p>
     *
     * @param data the wire-format data
     * @return the decoded {@code QuicPacket}
     * @since 0.1.0
     */
    public QuicPacket decodePacket(ByteBuffer data) {
        var buf = data.duplicate();
        int firstByte = buf.get() & 0xFF;
        boolean longHeader = (firstByte & LONG_HEADER_FLAG) != 0;

        if (longHeader) {
            return decodeLongHeader(buf, firstByte);
        }
        return decodeOneRtt(buf, firstByte);
    }

    // ── long header encode ──

    /**
     * Encodes an Initial, 0-RTT, or Handshake packet (RFC 9000 §17.2.2 – §17.2.4).
     * The frame region is measured first so the Length field is written at
     * its true size: Length = Packet Number + protected Payload = the frame
     * region plus the 16-byte AEAD tag the protection layer appends
     * (RFC 9000 §12.2). The {@link EncodedPacket}'s {@code headerLength}
     * covers the full unprotected header, INCLUDING the packet number (the
     * header-protection AAD); the packet number is its last {@code pnLength}
     * bytes.
     */
    private EncodedPacket encodeLong(QuicPacket packet) {
        int typeBits = switch (packet.type()) {
            case INITIAL -> 0x00;
            case ZERO_RTT -> 0x01;
            case HANDSHAKE -> 0x02;
            default -> throw new IllegalArgumentException("Not a long header type: " + packet.type());
        };
        int pnLength = packetNumberLength(packet.packetNumber());
        var payload = BufferPool.getBuffer(4 + framesWireSize(packet.frames()));
        encodePacketNumber(payload, packet.packetNumber(), pnLength);
        encodeFrames(payload, packet.frames());
        payload.flip();
        int payloadLength = payload.remaining();
        // Length covers the Packet Number plus the PROTECTED payload: the
        // frame region plus the AEAD tag (RFC 9000 §12.2).
        int lengthValue = payloadLength + QuicAead.TAG_LENGTH;

        int tokenBytes = packet.type() == QuicPacketType.INITIAL
                ? varintBytes(packet.token().length) + packet.token().length : 0;
        var buf = BufferPool.getBuffer(1 + 4 + 1 + packet.destinationCid().length
                + 1 + packet.sourceCid().length + tokenBytes + lengthFieldBytes(lengthValue) + payloadLength);
        // reserved bits (mask 0x0c) are zero before protection
        buf.put((byte) (LONG_HEADER_FLAG | FIXED_BIT | (typeBits << 4) | (pnLength - 1)));
        buf.putInt(QUIC_VERSION_1);
        putCid(buf, packet.destinationCid(), MAX_CID_LENGTH);
        putCid(buf, packet.sourceCid(), MAX_CID_LENGTH);
        if (packet.type() == QuicPacketType.INITIAL) {
            encodeVarInt(buf, packet.token().length);
            buf.put(packet.token());
        }
        encodeLengthField(buf, lengthValue);
        int headerExPn = buf.position(); // after the Length field
        buf.put(payload);
        buf.flip();
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        // headerLength covers the full unprotected header, including the
        // packet number (the header-protection AAD); pnOffset is the start
        // of its last pnLength bytes.
        int headerLength = headerExPn + pnLength;
        return new EncodedPacket(bytes, headerLength, headerLength - pnLength, pnLength);
    }

    /**
     * Encodes the long header's Length field (RFC 9000 §17.2). The spec
     * defines it as a plain variable-length integer (§16); every reference
     * encoding of it in the spec's own example packets (RFC 9001 A.2:
     * 0x449e, A.3: 0x4075) and in the reference stacks (aioquic's
     * {@code push_uint16(length | 0x4000)}) uses a 2-byte encoding with the
     * most-significant bits set — 4 bytes (offset 0x80000000) for values
     * above 14 bits — which still IS a §16 variable-length integer and
     * survives truncation by version-unaware middleboxes better than a
     * 1-byte form (the reason v2/RFC 9369 mandates it outright).
     *
     * @throws IllegalArgumentException for a value that would not fit a
     *         single QUIC packet
     */
    private static void encodeLengthField(ByteBuffer buf, long value) {
        if (value < 16384) {
            buf.putShort((short) (0x4000 | value));
        } else if (value < 1 << 30) {
            buf.putInt((int) (0x80000000L | value));
        } else {
            throw new IllegalArgumentException(
                    "Length " + value + " exceeds 2^30 — no single QUIC packet is that large");
        }
    }

    /** The wire size of the Length field for the given value. */
    private static int lengthFieldBytes(long value) {
        return value < 16384 ? 2 : 4;
    }

    /**
     * Encodes a Retry packet (RFC 9000 §17.2.5): no Packet Number, no
     * Length field; the Retry Token is followed by the 16-byte Retry
     * Integrity Tag. The four Unused bits are set to 0 (arbitrary value).
     */
    private ByteBuffer encodeRetry(QuicPacket packet) {
        if (packet.retryIntegrityTag().length != RETRY_TAG_LENGTH) {
            throw new IllegalArgumentException(
                    "Retry Integrity Tag must be " + RETRY_TAG_LENGTH + " bytes (RFC 9000 §17.2.5)");
        }
        var buf = BufferPool.getBuffer(1 + 4 + 1 + packet.destinationCid().length
                + 1 + packet.sourceCid().length + packet.token().length + RETRY_TAG_LENGTH);
        buf.put((byte) (LONG_HEADER_FLAG | FIXED_BIT | (0x03 << 4)));
        buf.putInt(QUIC_VERSION_1);
        putCid(buf, packet.destinationCid(), MAX_CID_LENGTH);
        putCid(buf, packet.sourceCid(), MAX_CID_LENGTH);
        buf.put(packet.token());
        buf.put(packet.retryIntegrityTag());
        buf.flip();
        return buf;
    }

    /**
     * Encodes a Version Negotiation packet (RFC 9000 §17.2.1): version
     * field 0, the echoed connection IDs (up to 2040 bytes each), then a
     * list of 32-bit supported versions. The seven Unused bits carry only
     * the Fixed Bit (SHOULD) per the spec's multiplexing recommendation.
     */
    private ByteBuffer encodeVersionNegotiation(QuicPacket packet) {
        var buf = BufferPool.getBuffer(1 + 4 + 1 + packet.destinationCid().length
                + 1 + packet.sourceCid().length + 4 * packet.supportedVersions().size());
        buf.put((byte) (LONG_HEADER_FLAG | FIXED_BIT));
        buf.putInt(0);
        putCid(buf, packet.destinationCid(), MAX_VN_CID_LENGTH);
        putCid(buf, packet.sourceCid(), MAX_VN_CID_LENGTH);
        for (var version : packet.supportedVersions()) {
            buf.putInt(version);
        }
        buf.flip();
        return buf;
    }

    /**
     * Encodes a 1-RTT short header packet (RFC 9000 §17.3.1). Spin,
     * reserved and key-phase bits are zero before protection.
     */
    private EncodedPacket encodeOneRtt(QuicPacket packet) {
        int pnLength = packetNumberLength(packet.packetNumber());
        var payload = BufferPool.getBuffer(4 + framesWireSize(packet.frames()));
        encodePacketNumber(payload, packet.packetNumber(), pnLength);
        encodeFrames(payload, packet.frames());
        payload.flip();

        var buf = BufferPool.getBuffer(1 + packet.destinationCid().length + payload.remaining());
        buf.put((byte) (FIXED_BIT | (pnLength - 1)));
        buf.put(packet.destinationCid());
        int headerExPn = buf.position(); // byte 0 + the DCID (no length byte)
        buf.put(payload);
        buf.flip();
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        // headerLength covers the full short header, including the packet
        // number (the header-protection AAD); pnOffset is the start of its
        // last pnLength bytes.
        int headerLength = headerExPn + pnLength;
        return new EncodedPacket(bytes, headerLength, headerLength - pnLength, pnLength);
    }

    private static void putCid(ByteBuffer buf, byte[] cid, int max) {
        if (cid.length > max) {
            throw new IllegalArgumentException(
                    "Connection ID of " + cid.length + " bytes exceeds the maximum of " + max + " (RFC 9000 §17.2)");
        }
        buf.put((byte) cid.length);
        buf.put(cid);
    }

    // ── long header decode ──

    private QuicPacket decodeLongHeader(ByteBuffer buf, int firstByte) {
        if ((firstByte & FIXED_BIT) == 0) {
            throw new IllegalArgumentException(
                    "Long header packet with zero Fixed Bit must be discarded (RFC 9000 §17.2)");
        }
        int typeBits = (firstByte >> 4) & 0x03;
        int version = buf.getInt();

        if (version == 0) {
            // Version Negotiation (§17.2.1): type bits unused, no Length, no Packet Number
            var dcid = readCid(buf, MAX_VN_CID_LENGTH);
            var scid = readCid(buf, MAX_VN_CID_LENGTH);
            if (buf.remaining() % 4 != 0) {
                throw new IllegalArgumentException("Version Negotiation version list is not a multiple of 4 bytes");
            }
            var versions = new ArrayList<Integer>();
            while (buf.hasRemaining()) {
                versions.add(buf.getInt());
            }
            return new QuicPacket(QuicPacketType.VERSION_NEGOTIATION, dcid, scid,
                    QuicPacket.EMPTY, QuicPacket.EMPTY, versions, 0, List.of());
        }
        if (version != QUIC_VERSION_1) {
            throw new IllegalArgumentException(
                    "Unsupported QUIC version 0x" + Integer.toHexString(version)
                            + " — the server must answer with a Version Negotiation packet");
        }

        var dcid = readCid(buf, MAX_CID_LENGTH);
        var scid = readCid(buf, MAX_CID_LENGTH);
        int pnLength = (firstByte & 0x03) + 1;

        return switch (typeBits) {
            case 0x00 -> {
                // Initial (§17.2.2): Token Length + Token, then Length + PN + frames
                long tokenLength = decodeVarInt(buf);
                var token = readBytes(buf, tokenLength);
                yield readLongPayload(buf, QuicPacketType.INITIAL, dcid, scid, token, pnLength);
            }
            case 0x01, 0x02 -> {
                // 0-RTT (§17.2.3) / Handshake (§17.2.4): Length + PN + frames, no token
                yield readLongPayload(buf,
                        typeBits == 0x01 ? QuicPacketType.ZERO_RTT : QuicPacketType.HANDSHAKE,
                        dcid, scid, QuicPacket.EMPTY, pnLength);
            }
            case 0x03 -> {
                // Retry (§17.2.5): no Length, no Packet Number; the token
                // extends to the 16-byte integrity tag
                if (buf.remaining() < RETRY_TAG_LENGTH) {
                    throw new IllegalArgumentException(
                            "Retry packet shorter than the 16-byte integrity tag (RFC 9000 §17.2.5)");
                }
                var token = readBytes(buf, buf.remaining() - RETRY_TAG_LENGTH);
                var tag = readBytes(buf, RETRY_TAG_LENGTH);
                yield new QuicPacket(QuicPacketType.RETRY, dcid, scid, token, tag, List.of(), 0, List.of());
            }
            default -> throw new IllegalArgumentException("Unknown long header type: " + typeBits);
        };
    }

    /**
     * Reads the Length field, the Packet Number, and the frame region of
     * an Initial, 0-RTT, or Handshake packet. Length covers the Packet
     * Number plus the PROTECTED payload — the frame region plus the
     * 16-byte AEAD tag (RFC 9000 §12.2) — so after unprotection the frame
     * region is {@code length - pnLength - 16} bytes; the field must be at
     * least that much (an AEAD ciphertext is never shorter than its tag).
     */
    private static QuicPacket readLongPayload(ByteBuffer buf, QuicPacketType type,
                                              byte[] dcid, byte[] scid, byte[] token,
                                              int pnLength) {
        long length = decodeVarInt(buf);
        long frameRegion = length - pnLength - QuicAead.TAG_LENGTH;
        if (frameRegion < 0) {
            throw new IllegalArgumentException(
                    "Length field " + length + " shorter than the " + pnLength
                            + "-byte packet number plus the 16-byte AEAD tag (RFC 9000 §17.2)");
        }
        long packetNumber = decodePacketNumber(buf, pnLength);
        var frames = decodeFrames(bounded(buf, (int) frameRegion));
        return new QuicPacket(type, dcid, scid, token, QuicPacket.EMPTY, List.of(), packetNumber, frames);
    }

    private static byte[] readCid(ByteBuffer buf, int max) {
        int length = buf.get() & 0xFF;
        if (length > max) {
            throw new IllegalArgumentException(
                    "Connection ID length " + length + " exceeds the maximum of " + max + " (RFC 9000 §17.2)");
        }
        return readBytes(buf, length);
    }

    // ── short header decode ──

    private QuicPacket decodeOneRtt(ByteBuffer buf, int firstByte) {
        if ((firstByte & FIXED_BIT) == 0) {
            throw new IllegalArgumentException(
                    "Short header packet with zero Fixed Bit must be discarded (RFC 9000 §17.3.1)");
        }
        // spin bit (0x20) and reserved bits (0x18) are checked after header
        // protection is removed; the key phase (0x04) selects the protection key
        var dcid = readBytes(buf, shortHeaderCidLength);
        int pnLength = (firstByte & 0x03) + 1;
        long packetNumber = decodePacketNumber(buf, pnLength);
        var frames = decodeFrames(bounded(buf, buf.remaining()));
        return new QuicPacket(QuicPacketType.ONE_RTT, dcid, QuicPacket.EMPTY, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), packetNumber, frames);
    }

    // ── frames ──

    private static void encodeFrames(ByteBuffer buf, List<QuicFrame> frames) {
        for (var frame : frames) {
            encodeFrame(buf, frame);
        }
    }

    /**
     * Encodes a single frame with its family-specific field layout
     * (RFC 9000 §19). STREAM flag bits are derived from the record fields.
     */
    private static void encodeFrame(ByteBuffer buf, QuicFrame frame) {
        encodeVarInt(buf, wireType(frame));
        switch (frame) {
            case QuicFrame.Padding(), QuicFrame.Ping(), QuicFrame.HandshakeDone() -> {
            }
            case QuicFrame.Ack a -> {
                var ranges = a.ackRanges();
                if (ranges.isEmpty()) {
                    throw new IllegalArgumentException("ACK frame must carry at least one range (RFC 9000 §19.3)");
                }
                encodeVarInt(buf, a.largestAck());
                encodeVarInt(buf, a.ackDelay());
                // ACK Range Count = number of (Gap, Range) pairs after the first range
                encodeVarInt(buf, ranges.size() - 1L);
                encodeVarInt(buf, ranges.get(0).length());
                for (int i = 1; i < ranges.size(); i++) {
                    encodeVarInt(buf, ranges.get(i).gap());
                    encodeVarInt(buf, ranges.get(i).length());
                }
                if (a.ecnCounts() != null) {
                    encodeVarInt(buf, a.ecnCounts().ect0());
                    encodeVarInt(buf, a.ecnCounts().ect1());
                    encodeVarInt(buf, a.ecnCounts().ce());
                }
            }
            case QuicFrame.ResetStream r -> {
                encodeVarInt(buf, r.streamId());
                encodeVarInt(buf, r.errorCode());
                encodeVarInt(buf, r.finalSize());
            }
            case QuicFrame.StopSending s -> {
                encodeVarInt(buf, s.streamId());
                encodeVarInt(buf, s.errorCode());
            }
            case QuicFrame.Crypto c -> {
                encodeVarInt(buf, c.offset());
                encodeVarInt(buf, c.data().length);
                buf.put(c.data());
            }
            case QuicFrame.NewToken t -> {
                encodeVarInt(buf, t.token().length);
                buf.put(t.token());
            }
            case QuicFrame.Stream s -> {
                encodeVarInt(buf, s.streamId());
                if (s.offset() > 0) {
                    encodeVarInt(buf, s.offset());
                }
                encodeVarInt(buf, s.data().length);
                buf.put(s.data());
            }
            case QuicFrame.MaxData m -> encodeVarInt(buf, m.maximumData());
            case QuicFrame.MaxStreamData m -> {
                encodeVarInt(buf, m.streamId());
                encodeVarInt(buf, m.maximumStreamData());
            }
            case QuicFrame.MaxStreams m -> encodeVarInt(buf, m.maximumStreams());
            case QuicFrame.DataBlocked d -> encodeVarInt(buf, d.maximumData());
            case QuicFrame.StreamDataBlocked d -> {
                encodeVarInt(buf, d.streamId());
                encodeVarInt(buf, d.maximumStreamData());
            }
            case QuicFrame.StreamsBlocked b -> encodeVarInt(buf, b.maximumStreams());
            case QuicFrame.NewConnectionId n -> {
                if (n.connectionId().length < 1 || n.connectionId().length > MAX_CID_LENGTH) {
                    throw new IllegalArgumentException(
                            "NEW_CONNECTION_ID length must be 1..20 (RFC 9000 §19.15)");
                }
                if (n.statelessResetToken().length != 16) {
                    throw new IllegalArgumentException(
                            "Stateless Reset Token must be 16 bytes (RFC 9000 §19.15)");
                }
                encodeVarInt(buf, n.sequenceNumber());
                encodeVarInt(buf, n.retirePriorTo());
                buf.put((byte) n.connectionId().length);
                buf.put(n.connectionId());
                buf.put(n.statelessResetToken());
            }
            case QuicFrame.RetireConnectionId r -> encodeVarInt(buf, r.sequenceNumber());
            case QuicFrame.PathChallenge p -> {
                requireData(p.data(), PATH_DATA_LENGTH);
                buf.put(p.data());
            }
            case QuicFrame.PathResponse p -> {
                requireData(p.data(), PATH_DATA_LENGTH);
                buf.put(p.data());
            }
            case QuicFrame.ConnectionClose c -> {
                encodeVarInt(buf, c.errorCode());
                encodeVarInt(buf, c.frameType());
                encodeVarInt(buf, c.reason().length);
                buf.put(c.reason());
            }
            case QuicFrame.ConnectionCloseApp c -> {
                encodeVarInt(buf, c.errorCode());
                encodeVarInt(buf, c.reason().length);
                buf.put(c.reason());
            }
        }
    }

    /**
     * Returns the wire type value of a frame. For STREAM frames the low
     * three bits are the flag bits (OFF=0x04, LEN=0x02, FIN=0x01); the LEN
     * bit is always set because the length is known at encode time, and
     * the OFF bit only when the offset is non-zero.
     */
    private static long wireType(QuicFrame frame) {
        if (frame instanceof QuicFrame.Stream s) {
            int flags = (s.offset() > 0 ? STREAM_FLAG_OFF : 0) | STREAM_FLAG_LEN
                    | (s.fin() ? STREAM_FLAG_FIN : 0);
            return STREAM_TYPE_BASE | flags;
        }
        if (frame instanceof QuicFrame.Ack a) {
            return a.ecnCounts() == null ? 0x02 : 0x03;
        }
        return frame.type().code();
    }

    /**
     * Decodes the frames of a packet; the buffer must hold exactly the
     * frame region and must be consumed completely.
     */
    private static List<QuicFrame> decodeFrames(ByteBuffer buf) {
        var frames = new ArrayList<QuicFrame>();
        while (buf.hasRemaining()) {
            frames.add(decodeFrame(buf));
        }
        return frames;
    }

    private static QuicFrame decodeFrame(ByteBuffer buf) {
        long code = decodeVarInt(buf);
        // STREAM frames occupy 0x08..0x0f; the low three bits are flags (§19.8)
        if (code >= 0x08 && code <= 0x0F) {
            int flags = (int) code;
            long streamId = decodeVarInt(buf);
            long offset = (flags & STREAM_FLAG_OFF) != 0 ? decodeVarInt(buf) : 0;
            long length = (flags & STREAM_FLAG_LEN) != 0
                    ? decodeVarInt(buf) : buf.remaining();
            var data = readBytes(buf, length);
            boolean fin = (flags & STREAM_FLAG_FIN) != 0;
            return new QuicFrame.Stream(streamId, offset, data, fin);
        }
        return switch ((int) code) {
            case 0x00 -> new QuicFrame.Padding();
            case 0x01 -> new QuicFrame.Ping();
            case 0x02, 0x03 -> decodeAck(buf, code == 0x03);
            case 0x04 -> {
                long streamId = decodeVarInt(buf);
                long errorCode = decodeVarInt(buf);
                long finalSize = decodeVarInt(buf);
                yield new QuicFrame.ResetStream(streamId, errorCode, finalSize);
            }
            case 0x05 -> new QuicFrame.StopSending(decodeVarInt(buf), decodeVarInt(buf));
            case 0x06 -> {
                long offset = decodeVarInt(buf);
                long length = decodeVarInt(buf);
                yield new QuicFrame.Crypto(offset, readBytes(buf, length));
            }
            case 0x07 -> new QuicFrame.NewToken(readBytes(buf, decodeVarInt(buf)));
            case 0x10 -> new QuicFrame.MaxData(decodeVarInt(buf));
            case 0x11 -> new QuicFrame.MaxStreamData(decodeVarInt(buf), decodeVarInt(buf));
            case 0x12, 0x13 -> new QuicFrame.MaxStreams(code == 0x13, decodeVarInt(buf));
            case 0x14 -> new QuicFrame.DataBlocked(decodeVarInt(buf));
            case 0x15 -> new QuicFrame.StreamDataBlocked(decodeVarInt(buf), decodeVarInt(buf));
            case 0x16, 0x17 -> new QuicFrame.StreamsBlocked(code == 0x17, decodeVarInt(buf));
            case 0x18 -> {
                long seq = decodeVarInt(buf);
                long retire = decodeVarInt(buf);
                int length = buf.get() & 0xFF;
                if (length < 1 || length > MAX_CID_LENGTH) {
                    throw new IllegalArgumentException(
                            "NEW_CONNECTION_ID length " + length + " is not 1..20 (RFC 9000 §19.15)");
                }
                var cid = readBytes(buf, length);
                var resetToken = readBytes(buf, 16);
                yield new QuicFrame.NewConnectionId(seq, retire, cid, resetToken);
            }
            case 0x19 -> new QuicFrame.RetireConnectionId(decodeVarInt(buf));
            case 0x1a -> new QuicFrame.PathChallenge(readBytes(buf, PATH_DATA_LENGTH));
            case 0x1b -> new QuicFrame.PathResponse(readBytes(buf, PATH_DATA_LENGTH));
            case 0x1c -> {
                long errorCode = decodeVarInt(buf);
                long frameType = decodeVarInt(buf);
                var reason = readBytes(buf, decodeVarInt(buf));
                yield new QuicFrame.ConnectionClose(errorCode, frameType, reason);
            }
            case 0x1d -> new QuicFrame.ConnectionCloseApp(decodeVarInt(buf), readBytes(buf, decodeVarInt(buf)));
            case 0x1e -> new QuicFrame.HandshakeDone();
            default -> throw new IllegalArgumentException(
                    "Unknown QUIC frame type code: 0x" + Integer.toHexString((int) code));
        };
    }

    /**
     * Decodes an ACK frame (type 0x02, or 0x03 with the three ECN varints).
     * The first range has no gap field; its gap is recorded as 0.
     */
    private static QuicFrame.Ack decodeAck(ByteBuffer buf, boolean withEcn) {
        long largestAck = decodeVarInt(buf);
        long ackDelay = decodeVarInt(buf);
        long rangeCount = decodeVarInt(buf);
        long firstRange = decodeVarInt(buf);
        var ranges = new ArrayList<QuicFrame.AckRange>();
        ranges.add(new QuicFrame.AckRange(0, firstRange));
        for (long i = 0; i < rangeCount; i++) {
            long gap = decodeVarInt(buf);
            long rangeLength = decodeVarInt(buf);
            ranges.add(new QuicFrame.AckRange(gap, rangeLength));
        }
        QuicFrame.EcnCounts ecn = null;
        if (withEcn) {
            ecn = new QuicFrame.EcnCounts(decodeVarInt(buf), decodeVarInt(buf), decodeVarInt(buf));
        }
        return new QuicFrame.Ack(largestAck, ackDelay, ranges, ecn);
    }

    private static void requireData(byte[] data, int expectedLength) {
        if (data.length != expectedLength) {
            throw new IllegalArgumentException(
                    "Expected " + expectedLength + " bytes of frame data, got " + data.length);
        }
    }

    // ── variable-length integers (RFC 9000 §16) ──

    /**
     * Encodes a variable-length integer per RFC 9000 section 16.
     *
     * <p>The encoding uses the two most-significant bits of the first byte
     * to indicate the total length: 00 = 1 byte (6-bit value),
     * 01 = 2 bytes (14-bit value), 10 = 4 bytes (30-bit value),
     * 11 = 8 bytes (62-bit value).</p>
     *
     * @param buf   the target buffer
     * @param value the value to encode (must be non-negative)
     * @throws IllegalArgumentException if the value is negative or exceeds 2^62 - 1
     * @since 0.1.0
     */
    public static void encodeVarInt(ByteBuffer buf, long value) {
        if (value < 0) {
            throw new IllegalArgumentException("Variable-length integer must be non-negative: " + value);
        }
        if (value <= 63) {
            buf.put((byte) value);
        } else if (value <= 16383) {
            buf.putShort((short) (0x4000 | value));
        } else if (value <= 1073741823L) {
            buf.putInt((int) (0x80000000L | value));
        } else if (value <= 4611686018427387903L) {
            buf.putLong(0xC000000000000000L | value);
        } else {
            throw new IllegalArgumentException("Value too large for QUIC variable-length integer: " + value);
        }
    }

    /**
     * Decodes a variable-length integer per RFC 9000 section 16.
     *
     * @param buf the source buffer positioned at the start of the encoded integer
     * @return the decoded value
     * @since 0.1.0
     */
    public static long decodeVarInt(ByteBuffer buf) {
        int firstByte = buf.get() & 0xFF;
        int prefix = firstByte >> 6;
        int required = 1 << prefix;
        if (buf.remaining() < required - 1) {
            throw new IllegalArgumentException(
                    "Truncated variable-length integer: " + required + " bytes encoded, "
                            + (buf.remaining() + 1) + " available");
        }

        return switch (prefix) {
            case 0 -> firstByte & 0x3F;
            case 1 -> {
                int secondByte = buf.get() & 0xFF;
                yield ((long) (firstByte & 0x3F) << 8) | secondByte;
            }
            case 2 -> {
                long result = (firstByte & 0x3FL) << 24;
                result |= (long) (buf.get() & 0xFF) << 16;
                result |= (long) (buf.get() & 0xFF) << 8;
                result |= buf.get() & 0xFF;
                yield result;
            }
            case 3 -> {
                long result = (firstByte & 0x3FL) << 56;
                result |= (long) (buf.get() & 0xFF) << 48;
                result |= (long) (buf.get() & 0xFF) << 40;
                result |= (long) (buf.get() & 0xFF) << 32;
                result |= (long) (buf.get() & 0xFF) << 24;
                result |= (long) (buf.get() & 0xFF) << 16;
                result |= (long) (buf.get() & 0xFF) << 8;
                result |= buf.get() & 0xFF;
                yield result;
            }
            default -> throw new IllegalStateException("Unexpected prefix: " + prefix);
        };
    }

    /**
     * Returns the number of bytes a variable-length integer encoding of
     * the value occupies (RFC 9000 §16).
     *
     * @param value the value to encode
     * @return 1, 2, 4, or 8
     * @since 0.1.0
     */
    public static int varintBytes(long value) {
        if (value <= 63) return 1;
        if (value <= 16383) return 2;
        if (value <= 1073741823L) return 4;
        return 8;
    }

    // ── helpers ──

    /**
     * Total wire size of a frame list (used to allocate exact buffers).
     */
    private static int framesWireSize(List<QuicFrame> frames) {
        int size = 0;
        for (var frame : frames) {
            size += frameWireSize(frame);
        }
        return size;
    }

    private static int frameWireSize(QuicFrame frame) {
        return switch (frame) {
            case QuicFrame.Padding(), QuicFrame.Ping(), QuicFrame.HandshakeDone() -> 1;
            case QuicFrame.Ack a -> {
                int size = 1 + varintBytes(a.largestAck()) + varintBytes(a.ackDelay())
                        + varintBytes(a.ackRanges().size() - 1L) + varintBytes(a.ackRanges().get(0).length());
                for (int i = 1; i < a.ackRanges().size(); i++) {
                    size += varintBytes(a.ackRanges().get(i).gap()) + varintBytes(a.ackRanges().get(i).length());
                }
                if (a.ecnCounts() != null) {
                    size += varintBytes(a.ecnCounts().ect0()) + varintBytes(a.ecnCounts().ect1())
                            + varintBytes(a.ecnCounts().ce());
                }
                yield size;
            }
            case QuicFrame.ResetStream r -> 1 + varintBytes(r.streamId()) + varintBytes(r.errorCode())
                    + varintBytes(r.finalSize());
            case QuicFrame.StopSending s -> 1 + varintBytes(s.streamId()) + varintBytes(s.errorCode());
            case QuicFrame.Crypto c -> 1 + varintBytes(c.offset()) + varintBytes(c.data().length) + c.data().length;
            case QuicFrame.NewToken t -> 1 + varintBytes(t.token().length) + t.token().length;
            case QuicFrame.Stream s -> 1 + varintBytes(s.streamId())
                    + (s.offset() > 0 ? varintBytes(s.offset()) : 0)
                    + varintBytes(s.data().length) + s.data().length;
            case QuicFrame.MaxData m -> 1 + varintBytes(m.maximumData());
            case QuicFrame.MaxStreamData m -> 1 + varintBytes(m.streamId()) + varintBytes(m.maximumStreamData());
            case QuicFrame.MaxStreams m -> 1 + varintBytes(m.maximumStreams());
            case QuicFrame.DataBlocked d -> 1 + varintBytes(d.maximumData());
            case QuicFrame.StreamDataBlocked d -> 1 + varintBytes(d.streamId()) + varintBytes(d.maximumStreamData());
            case QuicFrame.StreamsBlocked b -> 1 + varintBytes(b.maximumStreams());
            case QuicFrame.NewConnectionId n -> 1 + varintBytes(n.sequenceNumber()) + varintBytes(n.retirePriorTo())
                    + 1 + n.connectionId().length + 16;
            case QuicFrame.RetireConnectionId r -> 1 + varintBytes(r.sequenceNumber());
            case QuicFrame.PathChallenge p -> 1 + PATH_DATA_LENGTH;
            case QuicFrame.PathResponse p -> 1 + PATH_DATA_LENGTH;
            case QuicFrame.ConnectionClose c -> 1 + varintBytes(c.errorCode()) + varintBytes(c.frameType())
                    + varintBytes(c.reason().length) + c.reason().length;
            case QuicFrame.ConnectionCloseApp c -> 1 + varintBytes(c.errorCode())
                    + varintBytes(c.reason().length) + c.reason().length;
        };
    }

    private int packetNumberLength(long packetNumber) {
        if (packetNumber <= 0xFF) return 1;
        if (packetNumber <= 0xFFFF) return 2;
        if (packetNumber <= 0xFFFFFFL) return 3;
        return 4;
    }

    private static void encodePacketNumber(ByteBuffer buf, long packetNumber, int length) {
        switch (length) {
            case 1 -> buf.put((byte) packetNumber);
            case 2 -> buf.putShort((short) packetNumber);
            case 3 -> {
                buf.put((byte) (packetNumber >> 16));
                buf.putShort((short) packetNumber);
            }
            case 4 -> buf.putInt((int) packetNumber);
        }
    }

    private static long decodePacketNumber(ByteBuffer buf, int length) {
        return switch (length) {
            case 1 -> buf.get() & 0xFFL;
            case 2 -> buf.getShort() & 0xFFFFL;
            case 3 -> ((buf.get() & 0xFFL) << 16) | (buf.getShort() & 0xFFFFL);
            case 4 -> buf.getInt() & 0xFFFFFFFFL;
            default -> throw new IllegalArgumentException("Invalid packet number length: " + length);
        };
    }

    /**
     * Returns a view of {@code count} bytes at the buffer position,
     * checking bounds first.
     */
    private static ByteBuffer bounded(ByteBuffer buf, long count) {
        if (buf.remaining() < count) {
            throw new IllegalArgumentException(
                    "Truncated packet: need " + count + " bytes, " + buf.remaining() + " remaining");
        }
        var view = buf.slice();
        view.limit((int) count);
        return view;
    }

    /**
     * Reads exactly {@code count} bytes.
     */
    private static byte[] readBytes(ByteBuffer buf, long count) {
        if (buf.remaining() < count) {
            throw new IllegalArgumentException(
                    "Truncated frame: need " + count + " bytes, " + buf.remaining() + " remaining");
        }
        var bytes = new byte[(int) count];
        buf.get(bytes);
        return bytes;
    }
}
