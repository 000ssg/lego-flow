package ssg.legoflow.network.dns.protocol;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.rdata.*;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

/**
 * Encode -> decode round-trip coverage for the record types and name
 * handling the existing suites left untested: DNSKEY, RRSIG (incl. the
 * signature-length computation), DS, NSEC/NSEC3/NSEC3PARAM (bitmaps),
 * CAA, NAPTR, OPT (EDNS options), name compression pointers, the raw
 * RDATA fallback for unknown types, and the canonical (lowercase) RDATA
 * encoding.
 */
class DnsCodecWireRoundTripTest {

    private DnsMessage roundTrip(DnsMessage message) {
        byte[] wire = DnsCodec.encode(message);
        return DnsCodec.decode(wire);
    }

    private DnsMessage messageWith(DnsRecord... records) {
        var builder = DnsMessage.builder()
                .id(0xBEEF)
                .qr(true)
                .rd(true);
        for (DnsRecord r : records) {
            builder.addAnswer(r);
        }
        return builder.build();
    }

    @Test
    void dnskeyRoundTrip() {
        byte[] key = new byte[264];
        key[0] = 3;
        key[1] = 1; // 0x010003
        key[2] = 0;
        var record = DnsRecord.of("example.com.", 3600,
                new DnskeyRecord(257, 3, 8, key));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var dk = (DnskeyRecord) decoded.rdata();
        assertThat(dk.flags()).isEqualTo(257);
        assertThat(dk.protocol()).isEqualTo(3);
        assertThat(dk.algorithm()).isEqualTo(8);
        assertThat(dk.publicKey()).isEqualTo(key);
    }

    @Test
    void rrsigRoundTripKeepsSignature() {
        byte[] signature = new byte[256];
        for (int i = 0; i < signature.length; i++) signature[i] = (byte) i;
        var record = DnsRecord.of("www.example.com.", 300, new RrsigRecord(
                RecordType.A, 8, 3, 300,
                Instant.ofEpochSecond(1_900_000_000L),
                Instant.ofEpochSecond(1_800_000_000L),
                12345, DnsName.of("example.com."), signature));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var rrsig = (RrsigRecord) decoded.rdata();
        assertThat(rrsig.typeCovered()).isEqualTo(RecordType.A);
        assertThat(rrsig.algorithm()).isEqualTo(8);
        assertThat(rrsig.labels()).isEqualTo(3);
        assertThat(rrsig.originalTtl()).isEqualTo(300);
        assertThat(rrsig.expiration()).isEqualTo(Instant.ofEpochSecond(1_900_000_000L));
        assertThat(rrsig.inception()).isEqualTo(Instant.ofEpochSecond(1_800_000_000L));
        assertThat(rrsig.keyTag()).isEqualTo(12345);
        assertThat(rrsig.signerName()).isEqualTo(DnsName.of("example.com."));
        assertThat(rrsig.signature()).isEqualTo(signature);
    }

    @Test
    void dsRoundTrip() {
        byte[] digest = new byte[32];
        for (int i = 0; i < digest.length; i++) digest[i] = (byte) (0xFF - i);
        var record = DnsRecord.of("example.com.", 3600,
                new DsRecord(1234, 8, DsRecord.DIGEST_SHA256, digest));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var ds = (DsRecord) decoded.rdata();
        assertThat(ds.keyTag()).isEqualTo(1234);
        assertThat(ds.algorithm()).isEqualTo(8);
        assertThat(ds.digestType()).isEqualTo(DsRecord.DIGEST_SHA256);
        assertThat(ds.digest()).isEqualTo(digest);
    }

    @Test
    void nsecRoundTripWithBitMaps() {
        var record = DnsRecord.of("www.example.com.", 300, new NsecRecord(
                DnsName.of("example.com."),
                Set.of(RecordType.A, RecordType.TXT, RecordType.MX)));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var nsec = (NsecRecord) decoded.rdata();
        assertThat(nsec.nextDomainName()).isEqualTo(DnsName.of("example.com."));
        assertThat(nsec.types()).containsExactlyInAnyOrder(RecordType.A, RecordType.TXT, RecordType.MX);
    }

    @Test
    void nsec3RoundTrip() {
        byte[] salt = {1, 2, 3, 4};
        byte[] nextHash = new byte[20];
        var record = DnsRecord.of("ABCD.example.com.", 300, new Nsec3Record(
                1, 0, 10, salt, nextHash, Set.of(RecordType.A, RecordType.NS)));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var nsec3 = (Nsec3Record) decoded.rdata();
        assertThat(nsec3.hashAlgorithm()).isEqualTo(1);
        assertThat(nsec3.flags()).isEqualTo(0);
        assertThat(nsec3.iterations()).isEqualTo(10);
        assertThat(nsec3.salt()).isEqualTo(salt);
        assertThat(nsec3.nextHashedOwner()).isEqualTo(nextHash);
        assertThat(nsec3.types()).containsExactlyInAnyOrder(RecordType.A, RecordType.NS);
    }

    @Test
    void nsec3paramRoundTrip() {
        byte[] salt = {9, 8, 7};
        var record = DnsRecord.of("example.com.", 3600,
                new Nsec3ParamRecord(1, 0, 50, salt));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var n3p = (Nsec3ParamRecord) decoded.rdata();
        assertThat(n3p.hashAlgorithm()).isEqualTo(1);
        assertThat(n3p.flags()).isEqualTo(0);
        assertThat(n3p.iterations()).isEqualTo(50);
        assertThat(n3p.salt()).isEqualTo(salt);
    }

    @Test
    void caaRoundTrip() {
        var record = DnsRecord.of("example.com.", 3600,
                CaaRecord.of(0, "issue", "ca.example.net"));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var caa = (CaaRecord) decoded.rdata();
        assertThat(caa.flags()).isEqualTo(0);
        assertThat(caa.tag()).isEqualTo("issue");
        assertThat(caa.value()).isEqualTo("ca.example.net");
    }

    @Test
    void naptrRoundTrip() {
        var record = DnsRecord.of("_sip._udp.example.com.", 300,
                NaptrRecord.of(100, 10, "U", "sip+D2U", "!^.*$!sip:10@example!", "_sip._tcp.example.com."));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var naptr = (NaptrRecord) decoded.rdata();
        assertThat(naptr.order()).isEqualTo(100);
        assertThat(naptr.preference()).isEqualTo(10);
        assertThat(naptr.flags()).isEqualTo("U");
        assertThat(naptr.service()).isEqualTo("sip+D2U");
        assertThat(naptr.regexp()).isEqualTo("!^.*$!sip:10@example!");
        assertThat(naptr.replacement()).isEqualTo(DnsName.of("_sip._tcp.example.com."));
    }

    @Test
    void optRoundTripWithOptions() {
        var opt = new OptRecord(4096, 0, 0, true, List.of(
                new OptRecord.EdnsOption(OptRecord.EdnsOption.NSID, new byte[]{1, 2, 3, 4})));
        var record = DnsRecord.of(DnsName.ROOT, 0, opt);
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        var decodedOpt = (OptRecord) decoded.rdata();
        assertThat(decodedOpt.udpPayloadSize()).isEqualTo(4096);
        assertThat(decodedOpt.dnssecOk()).isTrue();
        assertThat(decodedOpt.options()).hasSize(1);
        assertThat(decodedOpt.options().get(0).code()).isEqualTo(3);
        assertThat(decodedOpt.options().get(0).data()).isEqualTo(new byte[]{1, 2, 3, 4});
    }

    @Test
    void nameCompressionPointerRoundTrip() {
        // the same name in question and answer -> the answer name is encoded
        // as a 0xC0xx pointer and must decode back to the full name
        var q = new DnsQuestion(DnsName.of("deep.sub.example.com."), RecordType.A, RecordClass.IN);
        var msg = DnsMessage.builder()
                .id(7)
                .qr(true)
                .addQuestion(q)
                .addAnswer(DnsRecord.of("deep.sub.example.com.", 60, ARecord.of("1.2.3.4")))
                .build();
        byte[] wire = DnsCodec.encode(msg);
        var decoded = DnsCodec.decode(wire);
        assertThat(decoded.questions().get(0).name()).isEqualTo(DnsName.of("deep.sub.example.com."));
        assertThat(decoded.answers().get(0).name()).isEqualTo(DnsName.of("deep.sub.example.com."));
        // the pointer form is shorter than the full name
        assertThat(wire.length).isLessThan(60);
    }

    @Test
    void truncatedPacketThrows() {
        var msg = messageWith(DnsRecord.of("www.example.com.", 60, ARecord.of("1.2.3.4")));
        byte[] wire = DnsCodec.encode(msg);
        assertThatThrownBy(() -> DnsCodec.decode(new byte[8]))
                .isInstanceOf(DnsFormatException.class);
        // cut inside the last record
        assertThatThrownBy(() -> DnsCodec.decode(
                java.util.Arrays.copyOf(wire, wire.length - 3)))
                .isInstanceOf(DnsFormatException.class);
    }

    @Test
    void unknownRecordTypeFallsBackToRawRdata() {
        // no question: the answer name is written in full (no compression),
        // so the type field sits right after it: 12 (header) + 17 ("www.example.com.")
        var msg = DnsMessage.builder().id(9).qr(true)
                .addAnswer(DnsRecord.of("www.example.com.", 60, ARecord.of("1.2.3.4")))
                .build();
        byte[] wire = DnsCodec.encode(msg);
        int typePos = 12 + 17; // type field (2 bytes, big-endian)
        assertThat(wire[typePos + 1] & 0xFF).as("type is A(1)").isEqualTo(1);
        wire[typePos] = 0x7F;
        wire[typePos + 1] = (byte) 0x0B; // type 32523 (unknown)
        var decoded = DnsCodec.decode(wire);
        assertThat(decoded.answers().get(0).rdata()).isInstanceOf(RawRData.class);
    }

    @Test
    void encodeRDataCanonicalLowercasesEmbeddedNames() {
        var rdata = CnameRecord.of("Target.EXAMPLE.COM");
        byte[] canonical = DnsCodec.encodeRDataCanonical(rdata);
        assertThat(new String(canonical))
                .isEqualTo("targetexamplecom ");
        // non-canonical keeps the original case
        byte[] plain = DnsCodec.encodeRData(rdata);
        assertThat(new String(plain)).contains("Target");
    }

    @Test
    void anyTypeRoundTripsAsRawRData() {
        var record = DnsRecord.of("www.example.com.", 60, new RawRData(RecordType.ANY, new byte[]{9, 8, 7}));
        var decoded = roundTrip(messageWith(record)).answers().get(0);
        assertThat(decoded.rdata()).isEqualTo(new RawRData(RecordType.ANY, new byte[]{9, 8, 7}));
    }

    @Test
    void txtStringOver255BytesThrows() {
        var record = DnsRecord.of("www.example.com.", 60,
                new ssg.legoflow.network.dns.rdata.TxtRecord(List.of("x".repeat(300))));
        assertThatThrownBy(() -> DnsCodec.encode(messageWith(record)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("255");
    }

    @Test
    void truncatedCompressionPointerThrows() {
        // 12-byte header (qdcount 1) + a question name that ends in a
        // single 0xC0 byte: the pointer needs a second byte for the offset
        byte[] packet = new byte[13];
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.putShort((short) 5);
        buf.putShort((short) 0x0100);
        buf.putShort((short) 1);
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        packet[12] = (byte) 0xC0;
        assertThatThrownBy(() -> DnsCodec.decode(packet))
                .isInstanceOf(DnsFormatException.class)
                .hasMessageContaining("pointer");
    }

    @Test
    void pointerLoopThrows() {
        // a name whose first "label" is a pointer to itself
        byte[] packet = new byte[12 + 2 + 10];
        ByteBuffer buf = ByteBuffer.wrap(packet);
        buf.putShort((short) 1);          // id
        buf.putShort((short) 0x0100);     // flags: standard query
        buf.putShort((short) 1);          // qdcount
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        packet[12] = (byte) 0xC0;
        packet[13] = 12;                  // pointer to offset 12 -> itself
        // pad the question fields so the packet is well-formed enough
        for (int i = 14; i < packet.length; i++) packet[i] = 0;
        assertThatThrownBy(() -> DnsCodec.decode(packet))
                .isInstanceOf(DnsFormatException.class);
    }
}
