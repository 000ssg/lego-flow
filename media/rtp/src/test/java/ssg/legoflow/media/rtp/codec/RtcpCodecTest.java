package ssg.legoflow.media.rtp.codec;

import org.junit.jupiter.api.Test;
import ssg.legoflow.media.rtp.rtcp.*;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link RtcpCodec}.
 */
class RtcpCodecTest {

    @Test
    void testEncodDecodeSenderReport() {
        var rr = new ReceptionReport(0xAAAAAAAAL, 25, 100,
                50000L, 320L, 0x12340000L, 5000L);
        var sr = new SenderReport(0x11111111L, 0x1234567890ABCDEFL,
                160000L, 500L, 80000L, List.of(rr));

        ByteBuffer encoded = RtcpCodec.encode(sr);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(SenderReport.class);
        var decodedSr = (SenderReport) decoded;
        assertThat(decodedSr.ssrc()).isEqualTo(0x11111111L);
        assertThat(decodedSr.ntpTimestamp()).isEqualTo(0x1234567890ABCDEFL);
        assertThat(decodedSr.rtpTimestamp()).isEqualTo(160000L);
        assertThat(decodedSr.senderPacketCount()).isEqualTo(500L);
        assertThat(decodedSr.senderOctetCount()).isEqualTo(80000L);
        assertThat(decodedSr.reports()).hasSize(1);
        assertThat(decodedSr.reports().getFirst().ssrc()).isEqualTo(0xAAAAAAAAL);
        assertThat(decodedSr.reports().getFirst().fractionLost()).isEqualTo(25);
        assertThat(decodedSr.reports().getFirst().cumulativeLost()).isEqualTo(100);
    }

    @Test
    void testEncodeDecodeSenderReportNoReports() {
        var sr = new SenderReport(0x22222222L, 0L, 0L, 0L, 0L, List.of());
        ByteBuffer encoded = RtcpCodec.encode(sr);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(SenderReport.class);
        var decodedSr = (SenderReport) decoded;
        assertThat(decodedSr.ssrc()).isEqualTo(0x22222222L);
        assertThat(decodedSr.reports()).isEmpty();
    }

    @Test
    void testEncodeDecodeReceiverReport() {
        var rr1 = new ReceptionReport(0xBBBBBBBBL, 128, -10,
                65536L, 100L, 0L, 0L);
        var rr2 = new ReceptionReport(0xCCCCCCCCL, 0, 0,
                1000L, 50L, 0x56780000L, 3000L);
        var receiverReport = new ReceiverReport(0x33333333L, List.of(rr1, rr2));

        ByteBuffer encoded = RtcpCodec.encode(receiverReport);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(ReceiverReport.class);
        var decodedRr = (ReceiverReport) decoded;
        assertThat(decodedRr.ssrc()).isEqualTo(0x33333333L);
        assertThat(decodedRr.reports()).hasSize(2);
        assertThat(decodedRr.reports().get(0).fractionLost()).isEqualTo(128);
        assertThat(decodedRr.reports().get(0).cumulativeLost()).isEqualTo(-10);
        assertThat(decodedRr.reports().get(1).ssrc()).isEqualTo(0xCCCCCCCCL);
    }

    @Test
    void testEncodeDecodeSourceDescription() {
        var items = List.of(
                new SdesItem(SdesItem.Type.CNAME, "user@host.example.com"),
                new SdesItem(SdesItem.Type.NAME, "Test User"),
                new SdesItem(SdesItem.Type.TOOL, "LegoFlow/1.0")
        );
        var chunk = new SdesChunk(0x44444444L, items);
        var sdes = new SourceDescription(List.of(chunk));

        ByteBuffer encoded = RtcpCodec.encode(sdes);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(SourceDescription.class);
        var decodedSdes = (SourceDescription) decoded;
        assertThat(decodedSdes.chunks()).hasSize(1);
        var decodedChunk = decodedSdes.chunks().getFirst();
        assertThat(decodedChunk.ssrc()).isEqualTo(0x44444444L);
        assertThat(decodedChunk.items()).hasSize(3);
        assertThat(decodedChunk.cname()).hasValue("user@host.example.com");
        assertThat(decodedChunk.items().get(1).value()).isEqualTo("Test User");
        assertThat(decodedChunk.items().get(2).type()).isEqualTo(SdesItem.Type.TOOL);
    }

    @Test
    void testEncodeDecodeSourceDescriptionMultipleChunks() {
        var chunk1 = new SdesChunk(0x11L,
                List.of(new SdesItem(SdesItem.Type.CNAME, "a@b.com")));
        var chunk2 = new SdesChunk(0x22L,
                List.of(new SdesItem(SdesItem.Type.CNAME, "c@d.com")));
        var sdes = new SourceDescription(List.of(chunk1, chunk2));

        ByteBuffer encoded = RtcpCodec.encode(sdes);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(SourceDescription.class);
        var decodedSdes = (SourceDescription) decoded;
        assertThat(decodedSdes.chunks()).hasSize(2);
        assertThat(decodedSdes.chunks().get(0).cname()).hasValue("a@b.com");
        assertThat(decodedSdes.chunks().get(1).cname()).hasValue("c@d.com");
    }

    @Test
    void testEncodeDecodeGoodbye() {
        var bye = new Goodbye(List.of(0x55555555L, 0x66666666L),
                Optional.of("Session ending"));

        ByteBuffer encoded = RtcpCodec.encode(bye);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(Goodbye.class);
        var decodedBye = (Goodbye) decoded;
        assertThat(decodedBye.ssrcList()).containsExactly(0x55555555L, 0x66666666L);
        assertThat(decodedBye.reason()).hasValue("Session ending");
    }

    @Test
    void testEncodeDecodeGoodbyeNoReason() {
        var bye = new Goodbye(List.of(0x77777777L), Optional.empty());

        ByteBuffer encoded = RtcpCodec.encode(bye);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(Goodbye.class);
        var decodedBye = (Goodbye) decoded;
        assertThat(decodedBye.ssrcList()).containsExactly(0x77777777L);
        assertThat(decodedBye.reason()).isEmpty();
    }

    @Test
    void testEncodeDecodeApplicationDefined() {
        byte[] appData = {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07};
        var app = new ApplicationDefined(0x88888888L, 5, "TEST", appData);

        ByteBuffer encoded = RtcpCodec.encode(app);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(ApplicationDefined.class);
        var decodedApp = (ApplicationDefined) decoded;
        assertThat(decodedApp.ssrc()).isEqualTo(0x88888888L);
        assertThat(decodedApp.subtype()).isEqualTo(5);
        assertThat(decodedApp.name()).isEqualTo("TEST");
        assertThat(decodedApp.data()).containsExactly(appData);
    }

    @Test
    void testEncodeDecodeApplicationDefinedNoData() {
        var app = new ApplicationDefined(0x99999999L, 0, "NOOP", new byte[0]);
        ByteBuffer encoded = RtcpCodec.encode(app);
        RtcpPacket decoded = RtcpCodec.decode(encoded);

        assertThat(decoded).isInstanceOf(ApplicationDefined.class);
        var decodedApp = (ApplicationDefined) decoded;
        assertThat(decodedApp.name()).isEqualTo("NOOP");
        assertThat(decodedApp.data()).isEmpty();
    }

    @Test
    void testEncodeDecodeCompoundPacket() {
        var sr = new SenderReport(0x11111111L, 1000L, 160000L, 10L, 1600L, List.of());
        var sdes = new SourceDescription(List.of(
                new SdesChunk(0x11111111L,
                        List.of(new SdesItem(SdesItem.Type.CNAME, "test@example.com")))));
        var compound = new CompoundPacket(List.of(sr, sdes));

        ByteBuffer encoded = RtcpCodec.encodeCompound(compound);
        CompoundPacket decoded = RtcpCodec.decodeCompound(encoded);

        assertThat(decoded.size()).isEqualTo(2);
        assertThat(decoded.first()).isInstanceOf(SenderReport.class);
        assertThat(decoded.packets().get(1)).isInstanceOf(SourceDescription.class);
    }

    @Test
    void testDecodeBufferTooSmall() {
        ByteBuffer buf = ByteBuffer.allocate(2);
        buf.flip();
        assertThatThrownBy(() -> RtcpCodec.decode(buf))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too small");
    }

    @Test
    void testDecodeUnknownPacketType() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        buf.put((byte) 0x80); // V=2, count=0
        buf.put((byte) 199);  // unknown PT
        buf.putShort((short) 1); // length=1 word
        buf.putInt(0);
        buf.flip();

        assertThatThrownBy(() -> RtcpCodec.decode(buf))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown");
    }

    @Test
    void testReceptionReportNegativeLost() {
        var rr = new ReceptionReport(0x11L, 0, -1, 100L, 0L, 0L, 0L);
        var receiverReport = new ReceiverReport(0x22L, List.of(rr));

        ByteBuffer encoded = RtcpCodec.encode(receiverReport);
        var decoded = (ReceiverReport) RtcpCodec.decode(encoded);
        assertThat(decoded.reports().getFirst().cumulativeLost()).isEqualTo(-1);
    }

    // ---- Golden vectors: byte-exact layout from RFC 3550 Section 6 ----
    // Pin the WIRE bytes independently of the decoder (round-trips are not
    // proof — Protocol Fix Discipline).

    @Test
    void testGoldenSenderReportHeader() {
        // RFC 3550 6.4.1: SR = common header(4) + SSRC(4) + sender info(20)
        // length field = (4+20)/4 = 6 words; total 28 bytes
        var sr = new SenderReport(0x11223344L, 0x1000000000000000L,
                90000L, 100L, 8000L, List.of());
        byte[] wire = toBytes(RtcpCodec.encode(sr));
        assertThat(wire).containsExactly(
                0x80, (byte) 0xC8, 0x00, 0x06,   // V=2 RC=0 | PT=200 | len=6 words
                0x11, 0x22, 0x33, 0x44,          // SSRC
                0x10, 0x00, 0x00, 0x00,          // NTP upper 32
                0x00, 0x00, 0x00, 0x00,          // NTP lower 32
                0x00, 0x01, 0x5F, 0x90,          // RTP ts 90000 = 0x15F90
                0x00, 0x00, 0x00, (byte) 0x64,   // sender packet count 100
                0x00, 0x00, 0x1F, (byte) 0x40);  // sender octet count 8000
    }

    @Test
    void testGoldenReceiverReport() {
        // RFC 3550 6.4.2: RR = common header(4) + SSRC(4) + report blocks(24 each)
        // 1 block: (4+24)/4 = 7 words; total 32 bytes
        var rr = new ReceptionReport(0xAAAABBBBL, 128, 256,
                0x100L, 42L, 0x20000000L, 0x40L);
        var report = new ReceiverReport(0x11111111L, List.of(rr));
        byte[] wire = toBytes(RtcpCodec.encode(report));
        assertThat(wire).containsExactly(
                (byte) 0x81, (byte) 0xC9, 0x00, 0x07, // V=2 RC=1 | PT=201 | len=7 words
                0x11, 0x11, 0x11, 0x11,               // SSRC of packet sender
                (byte) 0xAA, (byte) 0xAA, (byte) 0xBB, (byte) 0xBB, // report SSRC
                (byte) 0x80, 0x00, 0x01, 0x00,       // fraction 128 | cum lost 256 = 0x80000100
                0x00, 0x00, 0x01, 0x00,               // extended highest seq 0x100
                0x00, 0x00, 0x00, 0x2A,               // interarrival jitter 42
                0x20, 0x00, 0x00, 0x00,               // LSR 0x20000000
                0x00, 0x00, 0x00, 0x40);              // DLSR 0x40
    }

    @Test
    void testGoldenSdesCname() {
        // RFC 3550 6.5: chunk = SSRC(4) + items + END(1), padded to 32 bits
        // CNAME "u": 4 + (1+1+1) + 1 = 8 (no padding); length = 8/4 = 2 words
        var item = new SdesItem(SdesItem.Type.CNAME, "u");
        var sdes = new SourceDescription(List.of(new SdesChunk(0x55667788L, List.of(item))));
        byte[] wire = toBytes(RtcpCodec.encode(sdes));
        assertThat(wire).containsExactly(
                (byte) 0x81, (byte) 0xCA, 0x00, 0x02, // V=2 SC=1 | PT=202 | len=2 words
                0x55, 0x66, 0x77, (byte) 0x88,        // chunk SSRC
                0x01, 0x01, 0x75,                     // type CNAME=1, len=1, 'u'
                0x00);                                // END
    }

    @Test
    void testGoldenGoodbyeWithReason() {
        // RFC 3550 6.6: SSRC list + optional length octet + reason, padded to 32 bits
        // 4 + 1 + 2 + 1(pad) = 8 body; length = 2 words
        var bye = new Goodbye(List.of(0x99AABBCCL), Optional.of("ab"));
        byte[] wire = toBytes(RtcpCodec.encode(bye));
        assertThat(wire).containsExactly(
                (byte) 0x81, (byte) 0xCB, 0x00, 0x02, // V=2 SC=1 | PT=203 | len=2 words
                (byte) 0x99, (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, // SSRC
                0x02, 0x61, 0x62,                     // reason length 2, "ab"
                0x00);                                // padding
    }

    private static byte[] toBytes(ByteBuffer buf) {
        buf.rewind();
        byte[] out = new byte[buf.remaining()];
        buf.get(out);
        return out;
    }
}
