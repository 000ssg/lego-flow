package ssg.legoflow.ssh.kex;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.EcdhSha2Nistp256;
import ssg.legoflow.ssh.kex.EcdhSha2Nistp384;
import ssg.legoflow.ssh.kex.EcdhSha2Nistp521;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * Exchange-hash coverage for the NIST-curve ECDH kex algorithms. P-384 and
 * P-521 were previously only exercised for shared-secret agreement — their
 * {@code computeExchangeHash} (the RFC 5656 H value, [FREEZE-F4] layout) and
 * the shared P-256 point helpers went unexercised. The hash assertions
 * recompute H independently inside the test.
 */
class EcdhExchangeHashTest {

    private static void assertExchangeHash(KexAlgorithm kex, String expectedHashAlg,
                                           int hashLen) throws Exception {
        kex.init();
        String vC = "SSH-2.0-lego-flow-client";
        String vS = "SSH-2.0-OpenSSH_8.9";
        byte[] iC = "client-kex-init-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] iS = "server-kex-init-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] hostKey = "host-key-blob".getBytes(StandardCharsets.UTF_8);
        byte[] e = kex.localPublicValue();
        byte[] f = new byte[17];
        byte[] sharedSecret = new byte[33];
        for (int i = 0; i < sharedSecret.length; i++) sharedSecret[i] = (byte) (i & 0xFF);

        byte[] hash = kex.computeExchangeHash(vC, vS, iC, iS, hostKey, e, f, sharedSecret);
        assertThat(hash).hasSize(hashLen);

        // Independent recomputation of the frozen kex_gen_hash layout:
        // V_C || V_S || I_C || I_S || K_S || Q_C || Q_S || mpint(K)
        MessageDigest md = MessageDigest.getInstance(expectedHashAlg);
        md.update(stringBytes(vC));
        md.update(stringBytes(vS));
        md.update(stringBytes(iC));
        md.update(stringBytes(iS));
        md.update(stringBytes(hostKey));
        md.update(stringBytes(e));
        md.update(stringBytes(f));
        md.update(BigIntegerUtils.toMpintBytes(sharedSecret));
        assertThat(hash).isEqualTo(md.digest());
    }

    private static byte[] stringBytes(byte[] s) {
        byte[] len = ByteBuffer.allocate(4).putInt(s.length).array();
        byte[] out = new byte[4 + s.length];
        System.arraycopy(len, 0, out, 0, 4);
        System.arraycopy(s, 0, out, 4, s.length);
        return out;
    }

    private static byte[] stringBytes(String s) {
        return stringBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void p256ExchangeHashMatchesIndependentDigest() throws Exception {
        assertExchangeHash(new EcdhSha2Nistp256(), "SHA-256", 32);
    }

    @Test
    void p384ExchangeHashMatchesIndependentDigest() throws Exception {
        assertExchangeHash(new EcdhSha2Nistp384(), "SHA-384", 48);
    }

    @Test
    void p521ExchangeHashMatchesIndependentDigest() throws Exception {
        assertExchangeHash(new EcdhSha2Nistp521(), "SHA-512", 64);
    }

    @Test
    void p384AndP521PointEncoding() {
        var p384 = new EcdhSha2Nistp384();
        p384.init();
        byte[] q384 = p384.localPublicValue();
        assertThat(q384[0]).isEqualTo((byte) 0x04);
        assertThat(q384).hasSize(1 + 48 + 48);

        var p521 = new EcdhSha2Nistp521();
        p521.init();
        byte[] q521 = p521.localPublicValue();
        assertThat(q521[0]).isEqualTo((byte) 0x04);
        assertThat(q521).hasSize(1 + 66 + 66);
    }

    @Test
    void badRemotePublicValueThrows() {
        var kex = new EcdhSha2Nistp384();
        kex.init();
        // compressed prefix 0x02 — only uncompressed points are supported
        assertThatThrownBy(() -> kex.computeSharedSecret(new byte[]{0x02, 1, 2, 3}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("uncompressed");
    }

    @Test
    void p256CompressedPointEncoding() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        byte[] compressed = EcdhSha2Nistp256.encodeEcPointCompressed(pub.getW(), 32);
        assertThat(compressed).hasSize(33);
        boolean yOdd = pub.getW().getAffineY().testBit(0);
        assertThat(compressed[0]).isEqualTo(yOdd ? (byte) 0x03 : (byte) 0x02);
    }

    @Test
    void toFixedLengthStripsLeadingZeros() {
        byte[] input = new byte[33];
        input[0] = 0x00;
        for (int i = 1; i < 33; i++) input[i] = (byte) i;
        byte[] out = EcdhSha2Nistp256.toFixedLength(input, 32);
        assertThat(out).hasSize(32);
        assertThat(out).isEqualTo(Arrays.copyOfRange(input, 1, 33));
    }

    @Test
    void toFixedLengthPadsShortValues() {
        byte[] input = new byte[]{0x01, 0x02};
        byte[] out = EcdhSha2Nistp256.toFixedLength(input, 4);
        assertThat(out).containsExactly(0, 0, 0x01, 0x02);
    }
}
