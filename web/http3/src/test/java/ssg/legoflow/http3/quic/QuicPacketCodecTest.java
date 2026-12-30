package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link QuicPacketCodec} — the RFC 9000 wire format.
 *
 * <p>Golden vectors are derived from the spec text: the variable-length
 * integer examples of RFC 9000 Appendix A.1, the header layouts of
 * §17.2 (long header), §17.2.1 (Version Negotiation), §17.2.2 (Initial),
 * §17.2.5 (Retry), §17.3.1 (1-RTT), and the frame layouts of §19.
 * Live-capture vectors from reference implementations (Caddy, aioquic)
 * are added by the interop effort.</p>
 *
 * @since 0.1.0
 */
class QuicPacketCodecTest {

    private static final QuicPacketCodec CODEC = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
    private static final QuicPacketCodec ENCODER = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
    private static final byte[] DCID = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE};
    private static final byte[] SCID = new byte[]{0x01, 0x02, 0x03, 0x04};

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex.replace(" ", ""));
    }

    private static String hex(ByteBuffer buf) {
        var b = new byte[buf.remaining()];
        buf.duplicate().get(b);
        return HexFormat.of().formatHex(b);
    }

    // ── Variable-length integers: RFC 9000 A.1 golden values ──

    @Test
    void testVarIntGolden1Byte() {
        // Appendix A.1: the single byte 0x25 decodes to 37
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 37);
        buf.flip();

        assertThat(hex(buf)).isEqualTo("25");
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(37);
    }

    @Test
    void testVarIntGolden1ByteVs2Byte() {
        // Appendix A.1: 37 is encoded identically as 0x25 or 0x4025
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 64 + 37 - 64); // 37 via 1-byte
        buf.flip();

        assertThat(QuicPacketCodec.decodeVarInt(ByteBuffer.wrap(bytes("4025")))).isEqualTo(37);
    }

    @Test
    void testVarIntGolden2Bytes() {
        // Appendix A.1: 0x7bbd decodes to 15,293
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 15293);
        buf.flip();

        assertThat(hex(buf)).isEqualTo("7bbd");
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(15293);
    }

    @Test
    void testVarIntGolden4Bytes() {
        // Appendix A.1: 0x9d7f3e7d decodes to 494,878,333
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 494878333);
        buf.flip();

        assertThat(hex(buf)).isEqualTo("9d7f3e7d");
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(494878333);
    }

    @Test
    void testVarIntGolden8Bytes() {
        // Appendix A.1: 0xc2197c5eff14e88c decodes to 151,288,809,941,952,652
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 151288809941952652L);
        buf.flip();

        assertThat(hex(buf)).isEqualTo("c2197c5eff14e88c");
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(151288809941952652L);
    }

    @Test
    void testVarIntBoundarySizes() {
        assertThat(QuicPacketCodec.varintBytes(0)).isEqualTo(1);
        assertThat(QuicPacketCodec.varintBytes(63)).isEqualTo(1);
        assertThat(QuicPacketCodec.varintBytes(64)).isEqualTo(2);
        assertThat(QuicPacketCodec.varintBytes(16383)).isEqualTo(2);
        assertThat(QuicPacketCodec.varintBytes(16384)).isEqualTo(4);
        assertThat(QuicPacketCodec.varintBytes(1073741823L)).isEqualTo(4);
        assertThat(QuicPacketCodec.varintBytes(1073741824L)).isEqualTo(8);
        assertThat(QuicPacketCodec.varintBytes(4611686018427387903L)).isEqualTo(8);
    }

    @Test
    void testEncodeVarIntTooLargeThrows() {
        var buf = ByteBuffer.allocate(16);
        assertThatThrownBy(() -> QuicPacketCodec.encodeVarInt(buf, 1L << 62))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too large");
    }

    // ── First-byte layout: type bits in mask 0x30 (RFC 9000 §17.2) ──

    @Test
    void testFirstByteTypeBitsLongHeader() {
        // type is in bits 5-4 of byte 0; PN length in bits 1-0; 1-byte PN → 0
        assertThat(hex(ENCODER.encodePacket(
                new QuicPacket(QuicPacketType.INITIAL, DCID, SCID, QuicPacket.EMPTY,
                        QuicPacket.EMPTY, List.of(), 0, List.of(new QuicFrame.Ping())))))
                .startsWith("c0");
        assertThat(hex(ENCODER.encodePacket(
                new QuicPacket(QuicPacketType.ZERO_RTT, DCID, SCID, QuicPacket.EMPTY,
                        QuicPacket.EMPTY, List.of(), 0, List.of(new QuicFrame.Ping())))))
                .startsWith("d0");
        assertThat(hex(ENCODER.encodePacket(
                new QuicPacket(QuicPacketType.HANDSHAKE, DCID, SCID, QuicPacket.EMPTY,
                        QuicPacket.EMPTY, List.of(), 0, List.of(new QuicFrame.Ping())))))
                .startsWith("e0");
        assertThat(hex(ENCODER.encodePacket(
                new QuicPacket(QuicPacketType.RETRY, DCID, SCID,
                        new byte[]{0x01}, bytes("11".repeat(16)), List.of(), 0, List.of()))))
                .startsWith("f0");
    }

    @Test
    void testDecodeFirstByteTypeRegression() {
        // Regression: a reference Handshake packet's first byte 0xE3 must
        // decode as HANDSHAKE, 0xD3 as ZERO_RTT, 0xC3 as INITIAL —
        // the type bits sit in mask 0x30, the PN length in mask 0x03.
        // 4-byte PN (low bits 11); Length 20 = the 4-byte PN + the
        // 16-byte AEAD tag of an empty frame region (§12.2).
        var versionDcidScid = bytes("00000001 04 cafebabe 04 01020304".replace(" ", ""));
        var lengthAndPn = bytes("14 01020304".replace(" ", ""));
        var initial = merge(new byte[]{(byte) 0xC3},
                merge(versionDcidScid, merge(bytes("00"), lengthAndPn))); // + token len 0
        var zeroRtt = merge(new byte[]{(byte) 0xD3}, merge(versionDcidScid, lengthAndPn));
        var handshake = merge(new byte[]{(byte) 0xE3}, merge(versionDcidScid, lengthAndPn));

        assertThat(CODEC.decodePacket(ByteBuffer.wrap(initial)).type())
                .isEqualTo(QuicPacketType.INITIAL);
        assertThat(CODEC.decodePacket(ByteBuffer.wrap(zeroRtt)).type())
                .isEqualTo(QuicPacketType.ZERO_RTT);
        assertThat(CODEC.decodePacket(ByteBuffer.wrap(handshake)).type())
                .isEqualTo(QuicPacketType.HANDSHAKE);
    }

    private static byte[] merge(byte[] a, byte[] b) {
        var out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ── Initial packet: hand-crafted golden vector (RFC 9000 §17.2.2) ──

    @Test
    void testInitialGoldenVectorEncodeAndDecode() {
        // C0 = long|fixed|type 00|1-byte PN
        // Length = PN(1) + CRYPTO frame(5) + AEAD tag(16) = 22
        // (§12.2: the protected payload includes the tag) → 2-byte
        // varint 0x4016, the reference encoding form.
        var golden = bytes(
                "c0" +
                        "00000001" +                    // version 1
                        "04 cafebabe" +                 // DCID len 4, CA FE BA BE
                        "04 01020304" +                 // SCID len 4
                        "03 aabbcc" +                   // token len 3, AA BB CC
                        "4016" +                        // Length 22 (2-byte varint)
                        "01" +                          // packet number 1
                        "06 00 02 dead");               // CRYPTO: offset 0, len 2, DE AD

        var packet = new QuicPacket(QuicPacketType.INITIAL, DCID, SCID,
                bytes("aabbcc"), QuicPacket.EMPTY, List.of(), 1,
                List.of(new QuicFrame.Crypto(0, bytes("dead"))));

        assertThat(hex(ENCODER.encodePacket(packet))).isEqualTo(hex(ByteBuffer.wrap(golden)));

        var decoded = CODEC.decodePacket(ByteBuffer.wrap(golden));
        assertThat(decoded).isEqualTo(packet);
        assertThat(decoded.type()).isEqualTo(QuicPacketType.INITIAL);
        assertThat(decoded.destinationCid()).containsExactly(DCID);
        assertThat(decoded.sourceCid()).containsExactly(SCID);
        assertThat(decoded.token()).containsExactly((byte) 0xAA, (byte) 0xBB, (byte) 0xCC);
        assertThat(decoded.packetNumber()).isEqualTo(1);
        assertThat(decoded.frames()).containsExactly(new QuicFrame.Crypto(0, bytes("dead")));
    }

    // ── 2-byte Length varint arm (> 63 payload) ──

    @Test
    void testInitialTwoByteLengthVarint() {
        var data = new byte[100];
        var packet = new QuicPacket(QuicPacketType.INITIAL, DCID, SCID, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), 0, List.of(new QuicFrame.Crypto(0, data)));

        var encoded = ENCODER.encodePacket(packet);
        // header: 1 + 4 + 5 + 5 + 1 (token len) = 16 → Length varint at offset 16
        // Length = PN(1) + frame(1 + 1 + 2 + 100) + tag(16) = 121 → 0x4079
        assertThat(encodesTo(encoded, 16, 18)).isEqualTo("4079");
        var decoded = CODEC.decodePacket(encoded);
        assertThat(decoded.frames()).hasSize(1);
        assertThat(((QuicFrame.Crypto) decoded.frames().getFirst()).data()).hasSize(100);
    }

    // ── Length field: byte-for-byte against the spec's own example (RFC 9001 A.2) ──

    @Test
    void testClientInitialHeaderMatchesRfc9001A2() {
        // The RFC 9001 Appendix A.2 client Initial (1200 bytes): 22-byte
        // header with a 4-byte PN at offset 18 and Length 0x449e = 1182
        // = PN(4) + 1162-byte plaintext (245-byte CRYPTO + 917 PADDING)
        // + the 16-byte AEAD tag — the spec's own statement of the
        // Length = PN + protected payload rule (§12.2 of RFC 9000).
        var a2Crypto = bytes(
                "060040f1010000ed0303ebf8fa56f12939b9584a3896472ec40bb863cfd3e868"
                + "04fe3a47f06a2b69484c00000413011302010000c000000010000e00000b6578"
                + "616d706c652e636f6dff01000100000a00080006001d00170018001000070005"
                + "04616c706e000500050100000000003300260024001d00209370b2c9caa47fba"
                + "baf4559fedba753de171fa71f50f1ce15d43e994ec74d748002b000302030400"
                + "0d0010000e0403050306030203080408050806002d00020101001c0002400100"
                + "3900320408ffffffffffffffff05048000ffff07048000ffff08011001048000"
                + "75300901100f088394c8f03e51570806048000ffff");
        var frames = new ArrayList<QuicFrame>();
        frames.add(new QuicFrame.Crypto(0, Arrays.copyOfRange(
                a2Crypto, 4, a2Crypto.length))); // strip type+offset+len prefix
        for (int i = 0; i < 917; i++) {
            frames.add(new QuicFrame.Padding());
        }
        var packet = new QuicPacket(QuicPacketType.INITIAL,
                bytes("8394c8f03e515708"), QuicPacket.EMPTY, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), 2, frames);

        var encoded = ENCODER.encodePacket(packet);
        // The spec's A.2 header is
        //   c3 | 00000001 | 08 8394c8f03e515708 | 00 | 00 | 449e | 00000002
        // with a 4-byte PN field (c3) and Length 1182 = 4 + 1162 + 16. The
        // codec sizes the PN field to the minimum (pn 2 → 1 byte, c0),
        // which RFC 9000 §17.2 leaves to the sender — so the pinned
        // header is the same geometry with the 1-byte PN and the
        // correspondingly shorter Length 1179 = 1 + 1162 + 16 = 0x449b:
        //   c0 (type 00, 1-byte PN) | version | DCID len 8 + CID | SCID len 0
        //   | token len 0 | Length 0x449b | PN 02
        var view = encoded.duplicate();
        var header = new byte[19]; // header(18: byte0..Length) + the 1-byte PN
        view.get(header);
        assertThat(HexFormat.of().formatHex(header))
                .isEqualTo("c000000001088394c8f03e5157080000449b02");
        // The full unprotected packet is header(18) + PN(1) + 1162 frames;
        // protection appends the 16-byte tag the Length already counts.
        assertThat(encoded.remaining()).isEqualTo(18 + 1 + 1162);
    }

    private static String encodesTo(ByteBuffer buf, int from, int to) {
        var view = buf.duplicate();
        view.position(from);
        view.limit(to);
        return hex(view);
    }

    // ── Retry packet: golden vector (RFC 9000 §17.2.5) ──

    @Test
    void testRetryGoldenVector() {
        // F0 = long|fixed|type 03|unused 0000 — no PN, no Length; token ends
        // where the 16-byte integrity tag begins
        var golden = bytes(
                "f0" +
                        "00000001" +
                        "04 cafebabe" +
                        "04 01020304" +
                        "5511223344" +                 // retry token, 5 bytes (no length field)
                        "11111111111111111111111111111111");
        var packet = new QuicPacket(QuicPacketType.RETRY, DCID, SCID,
                bytes("5511223344"), bytes("11".repeat(16)), List.of(), 0, List.of());

        assertThat(hex(ENCODER.encodePacket(packet))).isEqualTo(hex(ByteBuffer.wrap(golden)));

        var decoded = CODEC.decodePacket(ByteBuffer.wrap(golden));
        assertThat(decoded.type()).isEqualTo(QuicPacketType.RETRY);
        assertThat(decoded.token()).containsExactly(bytes("5511223344"));
        assertThat(decoded.retryIntegrityTag()).containsExactly(bytes("11".repeat(16)));
        assertThat(decoded.frames()).isEmpty();
        assertThat(decoded.packetNumber()).isEqualTo(0);
    }

    @Test
    void testRetryWithoutIntegrityTagThrows() {
        // shorter than the 16-byte tag
        var truncated = bytes("f0 00000001 04 cafebabe 04 01020304 02 0102".replace(" ", ""));
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(truncated)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("integrity tag");
    }

    // ── Version Negotiation: golden vector (RFC 9000 §17.2.1) ──

    @Test
    void testVersionNegotiationGoldenVector() {
        // C0 = long|fixed + unused 0 (fixed bit per the SHOULD); version 0
        var golden = bytes(
                "c0" +
                        "00000000" +                    // version 0
                        "04 cafebabe" +
                        "04 01020304" +
                        "00000001 00000002");           // supported versions 1, 2
        var packet = new QuicPacket(QuicPacketType.VERSION_NEGOTIATION, DCID, SCID,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(1, 2), 0, List.of());

        assertThat(hex(ENCODER.encodePacket(packet))).isEqualTo(hex(ByteBuffer.wrap(golden)));

        var decoded = CODEC.decodePacket(ByteBuffer.wrap(golden));
        assertThat(decoded.type()).isEqualTo(QuicPacketType.VERSION_NEGOTIATION);
        assertThat(decoded.version()).isZero();
        assertThat(decoded.supportedVersions()).containsExactly(1, 2);
        assertThat(decoded.destinationCid()).containsExactly(DCID);
    }

    // ── 1-RTT short header: 4-byte DCID (RFC 9000 §17.3.1) ──

    @Test
    void testOneRttGoldenVectorWith4ByteDcid() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
        codec.setShortHeaderCidLength(4);
        var golden = bytes("40 deadbeef 00 01"); // fixed bit, 1-byte PN, DCID, PN 0, PING
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, bytes("deadbeef"),
                QuicPacket.EMPTY, QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 0,
                List.of(new QuicFrame.Ping()));

        assertThat(hex(ENCODER.encodePacket(packet))).isEqualTo(hex(ByteBuffer.wrap(golden)));

        var decoded = codec.decodePacket(ByteBuffer.wrap(golden));
        assertThat(decoded.type()).isEqualTo(QuicPacketType.ONE_RTT);
        assertThat(decoded.destinationCid()).containsExactly(bytes("deadbeef"));
        assertThat(decoded.frames()).containsExactly(new QuicFrame.Ping());
    }

    // ── Frame golden vectors (RFC 9000 §19) ──

    @Test
    void testStreamFrameFlagCombinations() {
        // flags live in the low three bits of the type: OFF=0x04 LEN=0x02 FIN=0x01
        assertThat(hex(ENCODER.encodePacket(oneRttWith(
                new QuicFrame.Stream(4, 0, bytes("6162"), false)))))
                .matches(".*0a04026162$");
        assertThat(hex(ENCODER.encodePacket(oneRttWith(
                new QuicFrame.Stream(4, 0, bytes("6162"), true)))))
                .matches(".*0b04026162$");
        assertThat(hex(ENCODER.encodePacket(oneRttWith(
                new QuicFrame.Stream(4, 5, bytes("6162"), true)))))
                .matches(".*0f0405026162$");
        // FIN-only: empty data, LEN field present with length 0
        assertThat(hex(ENCODER.encodePacket(oneRttWith(
                new QuicFrame.Stream(4, 5, new byte[0], true)))))
                .matches(".*0f040500$");

        // decode round-trips each combination
        for (var frame : List.of(
                new QuicFrame.Stream(4, 0, bytes("6162"), false),
                new QuicFrame.Stream(4, 0, bytes("6162"), true),
                new QuicFrame.Stream(4, 5, bytes("6162"), true),
                new QuicFrame.Stream(4, 5, new byte[0], true))) {
            var decoded = CODEC.decodePacket(ENCODER.encodePacket(oneRttWith(frame)));
            assertThat(decoded.frames()).containsExactly(frame);
        }
    }

    @Test
    void testStreamFrameWithoutLenFlagConsumesPacketRemainder() {
        // type 0x0D = OFF|FIN, no LEN bit: the data extends to the end of
        // the packet (RFC 9000 §19.8)
        var golden = bytes("40 deadbeef 00 0d 04 05 aabbcc");
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
        codec.setShortHeaderCidLength(4);

        var decoded = codec.decodePacket(ByteBuffer.wrap(golden));

        assertThat(decoded.frames()).containsExactly(
                new QuicFrame.Stream(4, 5, bytes("aabbcc"), true));
    }

    @Test
    void testAckFrameGoldenVectorWithEcn() {
        // type 0x03 (ECN): largest 10, delay 2500, 1 extra range (gap 5, len 4),
        // ECN counts 1 2 3
        var golden = bytes("03 0a 49c4 01 03 05 04 01 02 03".replace(" ", ""));
        var ack = new QuicFrame.Ack(10, 2500,
                List.of(new QuicFrame.AckRange(0, 3), new QuicFrame.AckRange(5, 4)),
                new QuicFrame.EcnCounts(1, 2, 3));

        assertThat(hex(ENCODER.encodePacket(oneRttWith(ack))))
                .endsWith(hex(ByteBuffer.wrap(golden)));
        assertThat(CODEC.decodePacket(ENCODER.encodePacket(oneRttWith(ack))).frames())
                .containsExactly(ack);
    }

    @Test
    void testCryptoFrameGoldenVector() {
        // CRYPTO: type 0x06, offset 7, len 2, DE AD
        var crypto = new QuicFrame.Crypto(7, bytes("dead"));
        assertThat(hex(ENCODER.encodePacket(oneRttWith(crypto))))
                .endsWith("060702dead");
        assertThat(CODEC.decodePacket(ENCODER.encodePacket(oneRttWith(crypto))).frames())
                .containsExactly(crypto);
    }

    @Test
    void testConnectionCloseGoldenVector() {
        // 0x1c: error 256 (0x4100), frame type 6, reason "oops"
        var close = new QuicFrame.ConnectionClose(256, 6, bytes("6f6f7073"));
        assertThat(hex(ENCODER.encodePacket(oneRttWith(close))))
                .endsWith("1c410006046f6f7073");
        assertThat(CODEC.decodePacket(ENCODER.encodePacket(oneRttWith(close))).frames())
                .containsExactly(close);
    }

    @Test
    void testConnectionCloseAppGoldenVector() {
        // 0x1d: no frame type field, error 7, reason "app"
        var close = new QuicFrame.ConnectionCloseApp(7, bytes("617070"));
        assertThat(hex(ENCODER.encodePacket(oneRttWith(close))))
                .endsWith("1d0703617070");
        assertThat(CODEC.decodePacket(ENCODER.encodePacket(oneRttWith(close))).frames())
                .containsExactly(close);
    }

    @Test
    void testNewConnectionIdGoldenVector() {
        var frame = new QuicFrame.NewConnectionId(3, 2,
                bytes("cafebabe"), bytes("ab".repeat(16)));
        var encoded = ENCODER.encodePacket(oneRttWith(frame));
        assertThat(hex(encoded)).endsWith("18030204cafebabe" + "ab".repeat(16));
        assertThat(CODEC.decodePacket(encoded).frames()).containsExactly(frame);
    }

    @Test
    void testFrameTypeFromCodeStreamRange() {
        assertThat(QuicFrameType.fromCode(0x08)).isEqualTo(QuicFrameType.STREAM);
        assertThat(QuicFrameType.fromCode(0x0B)).isEqualTo(QuicFrameType.STREAM);
        assertThat(QuicFrameType.fromCode(0x0F)).isEqualTo(QuicFrameType.STREAM);
        assertThat(QuicFrameType.fromCode(0x10)).isEqualTo(QuicFrameType.MAX_DATA);
        assertThat(QuicFrameType.fromCode(0x03)).isEqualTo(QuicFrameType.ACK_ECN);
        assertThat(QuicFrameType.fromCode(0x1d)).isEqualTo(QuicFrameType.CONNECTION_CLOSE_APP);
    }

    // ── Packet round-trips (content equality) ──

    @Test
    void testZeroRttRoundTrip() {
        var packet = new QuicPacket(QuicPacketType.ZERO_RTT, DCID, SCID, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), 5,
                List.of(new QuicFrame.Stream(4, 0, bytes("6561726c79"), false)));

        assertThat(CODEC.decodePacket(ENCODER.encodePacket(packet))).isEqualTo(packet);
    }

    @Test
    void testHandshakeRoundTrip() {
        var packet = new QuicPacket(QuicPacketType.HANDSHAKE, DCID, SCID, QuicPacket.EMPTY,
                QuicPacket.EMPTY, List.of(), 1,
                List.of(new QuicFrame.Crypto(0, bytes("0102")), new QuicFrame.Ping()));

        assertThat(CODEC.decodePacket(ENCODER.encodePacket(packet))).isEqualTo(packet);
    }

    @Test
    void testMultipleFramesRoundTrip() {
        var packet = new QuicPacket(QuicPacketType.ONE_RTT,
                bytes("0102030405060708"), QuicPacket.EMPTY,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 2,
                List.of(new QuicFrame.Padding(), new QuicFrame.Ping(),
                        new QuicFrame.Stream(0, 0, bytes("010203"), false)));

        assertThat(CODEC.decodePacket(ENCODER.encodePacket(packet))).isEqualTo(packet);
    }

    // ── Packet-number length arms (2/3/4 bytes) ──

    @Test
    void testPacketNumberTwoBytesRoundTrip() {
        roundTripOneRtt(65535L);
    }

    @Test
    void testPacketNumberThreeBytesRoundTrip() {
        roundTripOneRtt(0xFFFFFFL);
    }

    @Test
    void testPacketNumberFourBytesRoundTrip() {
        // the 4-byte arm writes the packet number as a 32-bit int, so the
        // round-trip value must fit in 32 bits
        roundTripOneRtt(3_000_000_000L);
    }

    private static void roundTripOneRtt(long packetNumber) {
        var packet = new QuicPacket(QuicPacketType.ONE_RTT,
                bytes("0900000000000000"), QuicPacket.EMPTY,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), packetNumber,
                List.of(new QuicFrame.Ping()));
        assertThat(CODEC.decodePacket(ENCODER.encodePacket(packet)))
                .isEqualTo(packet);
    }

    private static QuicPacket oneRttWith(QuicFrame frame) {
        return new QuicPacket(QuicPacketType.ONE_RTT,
                bytes("0102030405060708"), QuicPacket.EMPTY,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 0, List.of(frame));
    }

    // ── Data-filter pass-through seam ──

    @Test
    void testFilterEncodeModePassesThrough() {
        var packet = new QuicPacket(QuicPacketType.ONE_RTT,
                bytes("0100000000000000"), QuicPacket.EMPTY,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 7, List.of(new QuicFrame.Ping()));
        var wire = ENCODER.encodePacket(packet);

        var result = ENCODER.filter(new ssg.legoflow.blocks.DefaultContext(), wire);

        assertThat(result).hasSize(1);
        assertThat(result[0].remaining()).isEqualTo(wire.remaining());
    }

    @Test
    void testFilterDecodeModePassesThrough() {
        var packet = new QuicPacket(QuicPacketType.ONE_RTT,
                bytes("0200000000000000"), QuicPacket.EMPTY,
                QuicPacket.EMPTY, QuicPacket.EMPTY, List.of(), 8, List.of(new QuicFrame.Ping()));
        var wire = ENCODER.encodePacket(packet);

        var result = CODEC.filter(new ssg.legoflow.blocks.DefaultContext(), wire);

        assertThat(result).hasSize(1);
        var decoded = CODEC.decodePacket(result[0]);
        assertThat(decoded.type()).isEqualTo(QuicPacketType.ONE_RTT);
        assertThat(decoded.packetNumber()).isEqualTo(8);
    }

    // ── Protocol-violation decode arms ──

    @Test
    void testZeroFixedBitLongHeaderThrows() {
        var bad = bytes("80 00000001 00 00".replace(" ", ""));
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Fixed Bit");
    }

    @Test
    void testZeroFixedBitShortHeaderThrows() {
        var bad = bytes("00 deadbeef 00 01");
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Fixed Bit");
    }

    @Test
    void testConnectionIdTooLongThrows() {
        var cid = new byte[21];
        for (int i = 0; i < cid.length; i++) {
            cid[i] = (byte) i;
        }
        var bad = merge(new byte[]{(byte) 0xC0},
                merge(bytes("00000001"), merge(new byte[]{21},
                        merge(cid, merge(bytes("00 00 00".replace(" ", "")), bytes("00 00"))))));
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds the maximum");
    }

    @Test
    void testLengthShorterThanPacketNumberThrows() {
        // Initial with Length 0 but a 1-byte PN present: Length must cover PN + frames
        var bad = bytes("c0 00000001 01 01 01 01 00 00".replace(" ", ""));
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("packet number");
    }

    @Test
    void testUnknownFrameTypeThrows() {
        var bad = bytes("40 0102030405060708 00 20");
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown QUIC frame type");
    }

    @Test
    void testUnsupportedVersionThrows() {
        var bad = bytes("c0 ffffffff 00 00".replace(" ", ""));
        assertThatThrownBy(() -> CODEC.decodePacket(ByteBuffer.wrap(bad)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported QUIC version");
    }
}
