package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link QuicPacketCodec} — variable-length integer encoding/decoding
 * and packet encode/decode round-trips for each packet type.
 *
 * @since 0.1.0
 */
class QuicPacketCodecTest {

    // ── Variable-length integer encoding (RFC 9000 §16) ──

    @Test
    void testVarIntEncodeDecode1Byte() {
        // Values 0-63 use 1 byte
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 37);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(1);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(37);
    }

    @Test
    void testVarIntEncodeDecode1ByteMax() {
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 63);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(1);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(63);
    }

    @Test
    void testVarIntEncodeDecode1ByteZero() {
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 0);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(1);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(0);
    }

    @Test
    void testVarIntEncodeDecode2Bytes() {
        // Values 64-16383 use 2 bytes
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 15293);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(2);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(15293);
    }

    @Test
    void testVarIntEncodeDecode2BytesMin() {
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 64);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(2);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(64);
    }

    @Test
    void testVarIntEncodeDecode2BytesMax() {
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 16383);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(2);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(16383);
    }

    @Test
    void testVarIntEncodeDecode4Bytes() {
        // Values 16384-1073741823 use 4 bytes
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 494878333);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(4);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(494878333);
    }

    @Test
    void testVarIntEncodeDecode4BytesMin() {
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 16384);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(4);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(16384);
    }

    @Test
    void testVarIntEncodeDecode8Bytes() {
        // Values > 1073741823 use 8 bytes
        var buf = ByteBuffer.allocate(16);
        QuicPacketCodec.encodeVarInt(buf, 151288809941952652L);
        buf.flip();

        assertThat(buf.remaining()).isEqualTo(8);
        assertThat(QuicPacketCodec.decodeVarInt(buf)).isEqualTo(151288809941952652L);
    }

    @Test
    void testVarIntEncodeNegativeThrows() {
        var buf = ByteBuffer.allocate(16);
        assertThatThrownBy(() -> QuicPacketCodec.encodeVarInt(buf, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── Packet encode/decode round-trips ──

    @Test
    void testInitialPacketRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.INITIAL, 12345L, 0, List.of(ping), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.type()).isEqualTo(QuicPacketType.INITIAL);
        assertThat(decoded.connectionId()).isEqualTo(12345L);
        assertThat(decoded.version()).isEqualTo(QuicPacketCodec.QUIC_VERSION_1);
    }

    @Test
    void testHandshakePacketRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var crypto = QuicFrame.connectionFrame(QuicFrameType.CRYPTO, ByteBuffer.wrap(new byte[]{0x01, 0x02}));
        var packet = new QuicPacket(QuicPacketType.HANDSHAKE, 9999L, 1, List.of(crypto), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.type()).isEqualTo(QuicPacketType.HANDSHAKE);
        assertThat(decoded.connectionId()).isEqualTo(9999L);
    }

    @Test
    void testZeroRttPacketRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var stream = QuicFrame.streamFrame(4, ByteBuffer.wrap("early".getBytes()), 0, false);
        var packet = new QuicPacket(QuicPacketType.ZERO_RTT, 42L, 0, List.of(stream), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.type()).isEqualTo(QuicPacketType.ZERO_RTT);
        assertThat(decoded.connectionId()).isEqualTo(42L);
    }

    @Test
    void testRetryPacketRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var packet = new QuicPacket(QuicPacketType.RETRY, 777L, 0, List.of(), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.type()).isEqualTo(QuicPacketType.RETRY);
        assertThat(decoded.connectionId()).isEqualTo(777L);
    }

    @Test
    void testOneRttPacketRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 54321L, 10, List.of(ping), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.type()).isEqualTo(QuicPacketType.ONE_RTT);
        assertThat(decoded.connectionId()).isEqualTo(54321L);
    }

    @Test
    void testPacketWithStreamFrame() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var data = ByteBuffer.wrap("hello QUIC".getBytes());
        var stream = QuicFrame.streamFrame(4, data, 0, true);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 100L, 5, List.of(stream), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.frames()).hasSize(1);
        assertThat(decoded.frames().getFirst().type()).isEqualTo(QuicFrameType.STREAM);
    }

    @Test
    void testPacketWithMultipleFrames() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var stream = QuicFrame.streamFrame(0, ByteBuffer.wrap(new byte[]{1, 2, 3}), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 200L, 1, List.of(ping, stream), QuicPacketCodec.QUIC_VERSION_1);

        var encoded = codec.encodePacket(packet);
        var decoded = codec.decodePacket(encoded);

        assertThat(decoded.frames()).hasSizeGreaterThanOrEqualTo(2);
    }

    // ── Data-filter entry (doFilter) paths ──

    @Test
    void testFilterEncodeMode() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 1L, 7, List.of(ping),
                QuicPacketCodec.QUIC_VERSION_1);
        var wire = codec.encodePacket(packet);

        var result = codec.filter(new ssg.legoflow.blocks.DefaultContext(), wire);

        assertThat(result).hasSize(1);
        assertThat(result[0].remaining()).isEqualTo(wire.remaining());
    }

    @Test
    void testFilterDecodeMode() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 2L, 8, List.of(ping),
                QuicPacketCodec.QUIC_VERSION_1);
        var wire = codec.encodePacket(packet);

        var result = codec.filter(new ssg.legoflow.blocks.DefaultContext(), wire);

        assertThat(result).hasSize(1);
        var decoded = codec.decodePacket(result[0]);
        assertThat(decoded.type()).isEqualTo(QuicPacketType.ONE_RTT);
        assertThat(decoded.packetNumber()).isEqualTo(8);
    }

    // ── Frame-type branches in encode/decodeFrames ──

    @Test
    void testStreamFrameNullPayloadRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var stream = new QuicFrame(QuicFrameType.STREAM, 4, null, 0, true);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 3L, 9, List.of(stream),
                QuicPacketCodec.QUIC_VERSION_1);

        var decoded = codec.decodePacket(codec.encodePacket(packet));

        assertThat(decoded.frames()).hasSize(1);
        assertThat(decoded.frames().getFirst().type()).isEqualTo(QuicFrameType.STREAM);
    }

    @Test
    void testPaddingFrameDecodes() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var padding = new QuicFrame(QuicFrameType.PADDING, 0, ByteBuffer.allocate(0), 0, false);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 4L, 10,
                List.of(padding, ping), QuicPacketCodec.QUIC_VERSION_1);

        var decoded = codec.decodePacket(codec.encodePacket(packet));

        assertThat(decoded.frames()).anySatisfy(f ->
                assertThat(f.type()).isEqualTo(QuicFrameType.PADDING));
    }

    @Test
    void testCryptoFramePayloadRoundTrip() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var crypto = QuicFrame.connectionFrame(QuicFrameType.CRYPTO,
                ByteBuffer.wrap(new byte[]{(byte) 0xDE, (byte) 0xAD}));
        var packet = new QuicPacket(QuicPacketType.HANDSHAKE, 5L, 11, List.of(crypto),
                QuicPacketCodec.QUIC_VERSION_1);

        var decoded = codec.decodePacket(codec.encodePacket(packet));

        assertThat(decoded.frames()).hasSize(1);
        assertThat(decoded.frames().getFirst().type()).isEqualTo(QuicFrameType.CRYPTO);
        assertThat(decoded.frames().getFirst().payload().remaining()).isEqualTo(2);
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
        // The 4-byte arm writes the packet number as a 32-bit int, so the
        // round-trip value must fit in 32 bits (5 e9 exceeds 2^32)
        roundTripOneRtt(3_000_000_000L);
    }

    private static void roundTripOneRtt(long packetNumber) {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.ENCODE);
        var ping = new QuicFrame(QuicFrameType.PING, 0, ByteBuffer.allocate(0), 0, false);
        var packet = new QuicPacket(QuicPacketType.ONE_RTT, 9L, packetNumber,
                List.of(ping), QuicPacketCodec.QUIC_VERSION_1);

        var decoded = codec.decodePacket(codec.encodePacket(packet));

        assertThat(decoded.packetNumber()).isEqualTo(packetNumber);
        assertThat(decoded.connectionId()).isEqualTo(9L);
    }

    // ── VarInt error arm ──

    @Test
    void testEncodeVarIntTooLargeThrows() {
        var buf = ByteBuffer.allocate(16);
        assertThatThrownBy(() -> QuicPacketCodec.encodeVarInt(buf, 1L << 62))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too large");
    }

    // ── Hand-crafted long headers: DCID length arms ──

    @Test
    void testDecodeLongHeaderShortDcid() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
        // First byte: long header (0x80) | fixed (0x40) | INITIAL type 00 |
        // 1-byte PN (low 2 bits 00)
        var first = (byte) 0xC0;
        var bytes = new byte[]{
                first,
                0x00, 0x00, 0x00, 0x01, // version
                4,                      // DCID length 4 (< 8: byte-wise read)
                (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0,                      // SCID length 0
                0,                      // token length 0 (varint)
                0,                      // payload length 0 (varint)
                42                      // 1-byte packet number
        };

        var decoded = codec.decodePacket(ByteBuffer.wrap(bytes));

        assertThat(decoded.type()).isEqualTo(QuicPacketType.INITIAL);
        assertThat(decoded.connectionId()).isEqualTo(0xCAFEBABEL);
        assertThat(decoded.packetNumber()).isEqualTo(42);
    }

    @Test
    void testDecodeLongHeaderLongDcid() {
        var codec = new QuicPacketCodec(QuicPacketCodec.Mode.DECODE);
        // INITIAL type 00, 1-byte PN — same first byte as the short-DCID case
        var first = (byte) 0xC0;
        var cid = new byte[12];
        for (int i = 0; i < 12; i++) cid[i] = (byte) i;
        var bytes = new byte[]{
                first,
                0x00, 0x00, 0x00, 0x01, // version
                12,                     // DCID length 12 (> 8: read 8, skip rest)
                0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11,
                0,                      // SCID length 0
                0,                      // token length 0 (varint)
                0,                      // payload length 0 (varint)
                7                       // 1-byte packet number
        };

        var decoded = codec.decodePacket(ByteBuffer.wrap(bytes));

        assertThat(decoded.type()).isEqualTo(QuicPacketType.INITIAL);
        assertThat(decoded.connectionId()).isEqualTo(0x0001020304050607L);
        assertThat(decoded.packetNumber()).isEqualTo(7);
    }
}
