package ssg.legoflow.network.dns.rdata.dnssec;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.DnsName;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.rdata.DnskeyRecord;
import ssg.legoflow.network.dns.rdata.RrsigRecord;
import ssg.legoflow.network.dns.rdata.TxtRecord;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECPoint;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Negative/edge paths of {@link DnssecValidator}: unsupported algorithms,
 * undecodable signatures, the 16-bit DNSKEY exponent-length encoding
 * (RFC 3110), the ECDSA signature-length check, and the canonical RRset
 * sort tie-break on RDATA length.
 */
@Timeout(30)
class DnssecValidatorEdgeTest {

    private static RrsigRecord rrsig(int algorithm, int keyTag, byte[] signature) {
        return new RrsigRecord(RecordType.A, algorithm, 3, 300,
                Instant.now().plusSeconds(3600), Instant.now().minusSeconds(3600),
                keyTag, DnsName.of("example.com."), signature);
    }

    @Test
    void unsupportedAlgorithmFails() {
        var pair = rsaPair();
        var dnskey = rsaDnskey(pair, 5); // RSAMD5 — unsupported by the validator
        var rrsig = rrsig(5, dnskey.keyTag(), new byte[16]);
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(aRecord("10.0.0.1")))).isFalse();
    }

    @Test
    void undecodableRsaSignatureFailsInsteadOfThrowing() {
        var pair = rsaPair();
        var dnskey = rsaDnskey(pair, DnskeyRecord.ALGORITHM_RSA_SHA256);
        var rrsig = rrsig(DnskeyRecord.ALGORITHM_RSA_SHA256, dnskey.keyTag(),
                new byte[]{0x01, 0x02, 0x03}); // too short for SHA256withRSA
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(aRecord("10.0.0.1")))).isFalse();
    }

    @Test
    void rsaKeyWith16BitExponentLengthIsParsed() {
        // RFC 3110: when the exponent length does not fit in one byte the
        // first byte is 0 and the length is the following 16 bits. The key
        // itself is not a usable RSA modulus, so verification must fail —
        // but via the 2-byte-length branch, not a parse crash.
        var keyData = new byte[]{0, 0, 3, 1, 0, 3, 1, 2, 3, 4};
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, keyData);
        var rrsig = rrsig(DnskeyRecord.ALGORITHM_RSA_SHA256, dnskey.keyTag(), new byte[64]);
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(aRecord("10.0.0.1")))).isFalse();
    }

    @Test
    void ecdsaSignatureWrongLengthThrows() {
        var pair = ecPair();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, ecDnskeyBytes(pair));
        var rrsig = rrsig(DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, dnskey.keyTag(),
                new byte[63]); // one byte short of r||s
        // the length check throws inside verify()'s try/catch -> clean false
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(aRecord("10.0.0.1")))).isFalse();
    }

    @Test
    void canonicalSortTieBreaksOnRdataLength() throws Exception {
        // TXT RDATA is length-prefixed character strings, so the records
        // "a" -> {01 61} and "a","b" -> {01 61 01 62} form a true byte-prefix
        // pair with different lengths: the canonical RRset order is decided
        // by the length tie-break after the common bytes compare equal.
        var pair = rsaPair();
        var dnskey = rsaDnskey(pair, DnskeyRecord.ALGORITHM_RSA_SHA256);
        var shortRec = txt("a");
        var longRec = txt("a", "b");

        var base = rrsig(DnskeyRecord.ALGORITHM_RSA_SHA256, dnskey.keyTag(), new byte[1]);
        // sign over the CANONICAL order (shorter prefix first)
        byte[] data = signedData(base, "www.example.com",
                List.of(rdataBytes("a"), rdataBytes("a", "b")));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(data);

        var rrsig = new RrsigRecord(RecordType.TXT, base.algorithm(), base.labels(), base.originalTtl(),
                base.expiration(), base.inception(), base.keyTag(), base.signerName(), s.sign());
        // present the records in the NON-canonical order
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(longRec, shortRec))).isTrue();
    }

    // ---- helpers ----

    private static DnsRecord aRecord(String ip) {
        try {
            return DnsRecord.of("www.example.com", 300,
                    new ssg.legoflow.network.dns.rdata.ARecord(
                            (java.net.Inet4Address) java.net.InetAddress.getByName(ip)));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static DnsRecord txt(String... strings) {
        return DnsRecord.of("www.example.com", 300, new TxtRecord(List.of(strings)));
    }

    /** TXT canonical RDATA: length-prefixed character strings. */
    private static byte[] rdataBytes(String... strings) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String s : strings) {
            byte[] b = s.getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        return out.toByteArray();
    }

    /**
     * RFC 4035 6.2 signed data for a single-owner TXT RRset. All header
     * fields are taken from the RRSIG itself so the test-signer and the
     * validator can never disagree on a second boundary.
     */
    private static byte[] signedData(RrsigRecord rrsig, String owner, List<byte[]> rdatas) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeShort(out, RecordType.TXT.value());
        out.write(rrsig.algorithm());
        out.write(rrsig.labels());
        writeInt(out, (int) rrsig.originalTtl());
        writeInt(out, (int) rrsig.expiration().getEpochSecond());
        writeInt(out, (int) rrsig.inception().getEpochSecond());
        writeShort(out, rrsig.keyTag());
        writeName(out, "example.com");
        for (byte[] rd : rdatas) {
            writeName(out, owner);
            writeShort(out, RecordType.TXT.value());
            writeShort(out, 1); // class IN
            writeInt(out, (int) rrsig.originalTtl());
            writeShort(out, rd.length);
            out.write(rd, 0, rd.length);
        }
        return out.toByteArray();
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        for (int shift = 24; shift >= 0; shift -= 8) {
            out.write((v >> shift) & 0xFF);
        }
    }

    private static void writeName(ByteArrayOutputStream out, String dotted) {
        for (String label : dotted.split("\\.")) {
            byte[] b = label.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0);
    }

    private static KeyPair rsaPair() {
        try {
            var gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static KeyPair ecPair() {
        try {
            var gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(256);
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** RFC 3110 DNSKEY bytes for the given algorithm. */
    private static DnskeyRecord rsaDnskey(KeyPair pair, int algorithm) {
        RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
        byte[] exp = pub.getPublicExponent().toByteArray();
        byte[] mod = pub.getModulus().toByteArray();
        byte[] out = new byte[1 + exp.length + mod.length];
        out[0] = (byte) exp.length;
        System.arraycopy(exp, 0, out, 1, exp.length);
        System.arraycopy(mod, 0, out, 1 + exp.length, mod.length);
        return new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3, algorithm, out);
    }

    /** RFC 6605 DNSKEY bytes: uncompressed X(32) || Y(32). */
    private static byte[] ecDnskeyBytes(KeyPair pair) {
        ECPoint w = ((ECPublicKey) pair.getPublic()).getW();
        byte[] x = w.getAffineX().toByteArray();
        byte[] y = w.getAffineY().toByteArray();
        byte[] out = new byte[64];
        System.arraycopy(x, x.length - 32, out, 0, 32);
        System.arraycopy(y, y.length - 32, out, 32, 32);
        return out;
    }
}
