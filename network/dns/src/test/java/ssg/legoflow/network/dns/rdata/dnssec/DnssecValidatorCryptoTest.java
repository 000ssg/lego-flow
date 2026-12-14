package ssg.legoflow.network.dns.rdata.dnssec;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.*;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.rdata.CnameRecord;
import ssg.legoflow.network.dns.rdata.DnskeyRecord;
import ssg.legoflow.network.dns.rdata.RrsigRecord;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECPoint;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Positive-path DNSSEC verification: real RSA/SHA-256 and ECDSA-P256-SHA256
 * signatures over data the test HAND-ROLLS per RFC 4035 section 6.2 (independent
 * of the validator's internal construction). If the validator builds the
 * signed data differently from the spec, {@code Signature.verify} fails.
 */
@Timeout(30)
class DnssecValidatorCryptoTest {

    // ---- hand-rolled RFC 4035 6.2 signed-data construction (the spec) ----

    private static void putShort(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /** Lowercase wire name (canonical form). */
    private static void putName(ByteArrayOutputStream out, String dotted) {
        for (String label : dotted.split("\\.")) {
            byte[] b = label.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0);
    }

    /** Lowercase wire name as bytes (canonical RDATA for a CNAME). */
    private static byte[] wireNameBytes(String dotted) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        putName(out, dotted);
        return out.toByteArray();
    }

    private static byte[] signedData(RrsigRecord rrsig, String signer,
                                     List<String> owners, List<byte[]> canonicalRdatas) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        putShort(out, rrsig.typeCovered().value());
        out.write(rrsig.algorithm());
        out.write(rrsig.labels());
        putInt(out, (int) rrsig.originalTtl());
        putInt(out, (int) rrsig.expiration().getEpochSecond());
        putInt(out, (int) rrsig.inception().getEpochSecond());
        putShort(out, rrsig.keyTag());
        putName(out, signer);
        for (int i = 0; i < owners.size(); i++) {
            putName(out, owners.get(i));
            putShort(out, rrsig.typeCovered().value());
            putShort(out, 1); // class IN
            putInt(out, (int) rrsig.originalTtl());
            byte[] rd = canonicalRdatas.get(i);
            putShort(out, rd.length);
            out.write(rd, 0, rd.length);
        }
        return out.toByteArray();
    }

    // ---- fixtures ----

    private static KeyPair rsaKey() throws Exception {
        var gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        return gen.generateKeyPair();
    }

    /** RFC 3110 DNSKEY key encoding: expLen(1) + exponent + modulus. */
    private static byte[] rsaDnskeyBytes(KeyPair pair) {
        RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
        byte[] exp = pub.getPublicExponent().toByteArray();
        byte[] mod = pub.getModulus().toByteArray();
        byte[] out = new byte[1 + exp.length + mod.length];
        out[0] = (byte) exp.length;
        System.arraycopy(exp, 0, out, 1, exp.length);
        System.arraycopy(mod, 0, out, 1 + exp.length, mod.length);
        return out;
    }

    private static KeyPair ecKey() throws Exception {
        var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(256);
        return gen.generateKeyPair();
    }

    /** RFC 6605 DNSKEY key encoding: uncompressed X(32) || Y(32). */
    private static byte[] ecDnskeyBytes(KeyPair pair) {
        ECPoint w = ((ECPublicKey) pair.getPublic()).getW();
        byte[] x = w.getAffineX().toByteArray();
        byte[] y = w.getAffineY().toByteArray();
        byte[] out = new byte[64];
        System.arraycopy(x, x.length - 32, out, 0, 32);
        System.arraycopy(y, y.length - 32, out, 32, 32);
        return out;
    }

    /** DER ECDSA signature -> r||s (64 bytes, zero-padded). */
    private static byte[] derToRs(byte[] der) {
        // DER: 30 len 02 rlen r 02 slen s
        int pos = 2;
        assertThat(der[pos]).isEqualTo((byte) 0x02);
        int rLen = der[pos + 1] & 0xFF;
        byte[] r = Arrays.copyOfRange(der, pos + 2, pos + 2 + rLen);
        pos += 2 + rLen;
        assertThat(der[pos]).isEqualTo((byte) 0x02);
        int sLen = der[pos + 1] & 0xFF;
        byte[] s = Arrays.copyOfRange(der, pos + 2, pos + 2 + sLen);
        byte[] rs = new byte[64];
        System.arraycopy(r, Math.max(0, r.length - 32), rs, 32 - Math.min(32, r.length), Math.min(32, r.length));
        System.arraycopy(s, Math.max(0, s.length - 32), rs, 64 - Math.min(32, s.length), Math.min(32, s.length));
        return rs;
    }

    private static RrsigRecord rrsig(int keyTag, int algorithm, String signer, byte[] signature) {
        return new RrsigRecord(RecordType.A, algorithm, 3, 300,
                Instant.now().plusSeconds(3600), Instant.now().minusSeconds(3600),
                keyTag, DnsName.of(signer), signature);
    }

    // ---- RSA ----

    @Test
    void rsaSignatureOverHandRolledDataVerifies() throws Exception {
        var pair = rsaKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, rsaDnskeyBytes(pair));

        // three A records, deliberately unsorted, UPPERCASE owners (canonical
        // form must lowercase the owner names)
        String[] owners = {"WWW.Example.COM", "Api.Example.COM", "A.Example.COM"};
        byte[][] rdatas = {
                {10, 0, 0, 1}, {10, 0, 0, 2}, {10, 0, 0, 3}
        };
        List<DnsRecord> records = new ArrayList<>();
        for (int i = 0; i < owners.length; i++) {
            var addr = (Inet4Address) InetAddress.getByAddress(rdatas[i]);
            records.add(DnsRecord.of(owners[i], 300, new ARecord(addr)));
        }

        // hand-rolled spec construction, sorted by canonical RDATA (ascending)
        Integer[] order = {0, 1, 2};
        Arrays.sort(order, (a, b) -> {
            int c = 0;
            for (int i = 0; i < 4 && c == 0; i++) {
                c = (rdatas[a][i] & 0xFF) - (rdatas[b][i] & 0xFF);
            }
            return c;
        });
        List<String> sortedOwners = new ArrayList<>();
        List<byte[]> sortedRdatas = new ArrayList<>();
        for (int i : order) {
            sortedOwners.add(owners[i]);
            sortedRdatas.add(rdatas[i]);
        }

        var rrsig = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_RSA_SHA256, "example.com", new byte[1]);
        byte[] data = signedData(rrsig, "example.com", sortedOwners, sortedRdatas);
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(data);

        rrsig = new RrsigRecord(rrsig.typeCovered(), rrsig.algorithm(), rrsig.labels(), rrsig.originalTtl(),
                rrsig.expiration(), rrsig.inception(), rrsig.keyTag(), rrsig.signerName(), s.sign());
        assertThat(DnssecValidator.verify(rrsig, dnskey, records)).isTrue();
    }

    @Test
    void tamperedSignatureFails() throws Exception {
        var pair = rsaKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, rsaDnskeyBytes(pair));
        var records = List.of(DnsRecord.of("www.example.com", 300, ARecord.of("10.0.0.1")));
        var base = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_RSA_SHA256, "example.com", new byte[1]);
        byte[] data = signedData(base, "example.com", List.of("www.example.com"), List.of(new byte[]{10, 0, 0, 1}));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(data);
        byte[] sig = s.sign();
        sig[0] ^= 0x01; // tamper
        var rrsig = new RrsigRecord(base.typeCovered(), base.algorithm(), base.labels(), base.originalTtl(),
                base.expiration(), base.inception(), base.keyTag(), base.signerName(), sig);
        assertThat(DnssecValidator.verify(rrsig, dnskey, records)).isFalse();
    }

    @Test
    void rrsetDataMismatchFails() throws Exception {
        var pair = rsaKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, rsaDnskeyBytes(pair));
        // sign over 10.0.0.1, then present 10.0.0.9
        var base = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_RSA_SHA256, "example.com", new byte[1]);
        byte[] data = signedData(base, "example.com", List.of("www.example.com"), List.of(new byte[]{10, 0, 0, 1}));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(data);
        var rrsig = new RrsigRecord(base.typeCovered(), base.algorithm(), base.labels(), base.originalTtl(),
                base.expiration(), base.inception(), base.keyTag(), base.signerName(), s.sign());
        var forged = List.of(DnsRecord.of("www.example.com", 300, ARecord.of("10.0.0.9")));
        assertThat(DnssecValidator.verify(rrsig, dnskey, forged)).isFalse();
    }

    @Test
    void keyTagMismatchFails() throws Exception {
        var pair = rsaKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, rsaDnskeyBytes(pair));
        var records = List.of(DnsRecord.of("www.example.com", 300, ARecord.of("10.0.0.1")));
        var base = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_RSA_SHA256, "example.com", new byte[1]);
        byte[] data = signedData(base, "example.com", List.of("www.example.com"), List.of(new byte[]{10, 0, 0, 1}));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(pair.getPrivate());
        s.update(data);
        var wrongTag = new RrsigRecord(base.typeCovered(), base.algorithm(), base.labels(), base.originalTtl(),
                base.expiration(), base.inception(), base.keyTag() + 1, base.signerName(), s.sign());
        assertThat(DnssecValidator.verify(wrongTag, dnskey, records)).isFalse();
    }

    @Test
    void algorithmMismatchFails() throws Exception {
        var pair = rsaKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_RSA_SHA256, rsaDnskeyBytes(pair));
        var records = List.of(DnsRecord.of("www.example.com", 300, ARecord.of("10.0.0.1")));
        var wrongAlg = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, "example.com", new byte[1]);
        assertThat(DnssecValidator.verify(wrongAlg, dnskey, records)).isFalse();
    }

    // ---- ECDSA P-256 ----

    @Test
    void ecdsaSignatureOverCnameRrsetVerifies() throws Exception {
        var pair = ecKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, ecDnskeyBytes(pair));

        // CNAME RRset with UPPERCASE owner + target — canonical form must
        // lowercase both (owner in the RRs, target inside the RDATA)
        var record = DnsRecord.of("alias.Example.COM", 300, CnameRecord.of("Target.Example.COM"));
        byte[] cnameRdata = wireNameBytes("target.example.com");

        var base = new RrsigRecord(RecordType.CNAME, DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, 3, 300,
                Instant.now().plusSeconds(3600), Instant.now().minusSeconds(3600),
                dnskey.keyTag(), DnsName.of("example.com."), new byte[1]);
        byte[] data = signedData(base, "example.com", List.of("alias.Example.COM"), List.of(cnameRdata));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(pair.getPrivate());
        s.update(data);
        byte[] rs = derToRs(s.sign());

        var rrsig = new RrsigRecord(base.typeCovered(), base.algorithm(), base.labels(), base.originalTtl(),
                base.expiration(), base.inception(), base.keyTag(), base.signerName(), rs);
        assertThat(DnssecValidator.verify(rrsig, dnskey, List.of(record))).isTrue();
    }

    @Test
    void ecdsaWrongKeyLengthFails() throws Exception {
        var pair = ecKey();
        byte[] key = ecDnskeyBytes(pair);
        var shortKey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256,
                Arrays.copyOf(key, 63));
        var records = List.of(DnsRecord.of("alias.example.com", 300, CnameRecord.of("target.example.com")));
        var rrsig = rrsig(shortKey.keyTag(), DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, "example.com", new byte[64]);
        assertThat(DnssecValidator.verify(rrsig, shortKey, records)).isFalse();
    }

    @Test
    void ecdsaZeroPaddingAndHighBitBranchesVerify() throws Exception {
        var pair = ecKey();
        var dnskey = new DnskeyRecord(DnskeyRecord.FLAG_ZONE_KEY, 3,
                DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, ecDnskeyBytes(pair));
        var records = List.of(DnsRecord.of("www.example.com", 300, ARecord.of("10.0.0.1")));
        var base = rrsig(dnskey.keyTag(), DnskeyRecord.ALGORITHM_ECDSA_P256_SHA256, "example.com", new byte[1]);
        byte[] data = signedData(base, "example.com", List.of("www.example.com"), List.of(new byte[]{10, 0, 0, 1}));

        // Exercise the r||s -> DER conversion branches:
        // (a) r or s with a leading zero byte (trimLeadingZeros branch)
        // (b) r or s with the high bit set (positive-integer padding branch)
        // A leading zero occurs in ~1/128 signatures, so the loop is long
        // (P(not seen in 2048 attempts) < 1e-7); each iteration is a full
        // verify, so the branch round-trips through the production path.
        boolean zeroPaddedVerified = false;
        boolean highBitVerified = false;
        for (int attempt = 0; (!zeroPaddedVerified || !highBitVerified) && attempt < 2048; attempt++) {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(pair.getPrivate());
            s.update(data);
            byte[] rs = derToRs(s.sign());
            byte r0 = rs[0];
            byte s0 = rs[32];
            var rrsig = new RrsigRecord(base.typeCovered(), base.algorithm(), base.labels(), base.originalTtl(),
                    base.expiration(), base.inception(), base.keyTag(), base.signerName(), rs);
            assertThat(DnssecValidator.verify(rrsig, dnskey, records))
                    .as("attempt " + attempt).isTrue();
            if (r0 == 0x00 || s0 == 0x00) zeroPaddedVerified = true;
            if ((r0 & 0x80) != 0 || (s0 & 0x80) != 0) highBitVerified = true;
        }
        assertThat(zeroPaddedVerified).as("saw a leading-zero r/s within 2048 signatures").isTrue();
        assertThat(highBitVerified).as("saw a high-bit r/s within 2048 signatures").isTrue();
    }
}
