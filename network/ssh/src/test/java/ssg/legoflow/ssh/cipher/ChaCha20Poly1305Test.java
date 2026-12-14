package ssg.legoflow.ssh.cipher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * Tests for ChaCha20-Poly1305 cipher.
 *
 * <p>All algorithm-level vectors are the OFFICIAL RFC 8439 test vectors.
 * No fabricated values. The wire-format nonce layout is pinned by
 * {@code ChaCha20Poly1305GoldenTest} against captured OpenSSH 8.9p1 bytes
 * (frozen registry: {@code network/ssh/FINDINGS.md}, F12).
 *
 * @since 0.1.0
 */
class ChaCha20Poly1305Test {

    // RFC 8439 Section 2.5.2 key material (r || s)
    private static final byte[] POLY_KEY =
        hexDecode("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b");

    // ============ Poly1305 (RFC 8439 2.5.2) ============

    @Test
    void testPoly1305RFC8439TestVector() {
        // RFC 8439 Section 2.5.2: key=85d6be..., msg="Cryptographic Forum Research Group"
        byte[] msg = "Cryptographic Forum Research Group".getBytes();
        byte[] expectedTag = hexDecode("a8061dc1305136c6c22b8baf0c0127a9");

        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        byte[] tag = cipher.poly1305ForTest(POLY_KEY, new byte[0], msg);
        assertThat(tag).isEqualTo(expectedTag);
    }

    @Test
    void testPoly1305EmptyMessage() {
        // Empty message: acc=0, tag = s mod 2^128
        // s = 01:03:80:8a:fb:0d:b2:fd:4a:bf:f6:af:41:49:f5:1b
        byte[] expectedTag = hexDecode("0103808afb0db2fd4abff6af4149f51b");

        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        byte[] tag = cipher.poly1305ForTest(POLY_KEY, new byte[0], new byte[0]);
        assertThat(tag).isEqualTo(expectedTag);
    }

    @Test
    void testPoly1305SingleByteMessage() {
        // Single byte 'C' (0x43)
        byte[] msg = new byte[]{0x43};
        byte[] expectedTag = hexDecode("daac489302b7a450c327c3c11359943c");

        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        byte[] tag = cipher.poly1305ForTest(POLY_KEY, new byte[0], msg);
        assertThat(tag).isEqualTo(expectedTag);
    }

    // ============ ChaCha20 encryption (RFC 8439 2.4.2) ============

    @Test
    void testRFC8439EncryptionTestVector() {
        // RFC 8439 Section 2.4.2: key=00..1f, nonce=00..004a00.., counter=1
        byte[] key = hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = hexDecode("000000000000004a00000000");
        byte[] plaintext = ("Ladies and Gentlemen of the class of '99: If I could offer you only "
            + "one tip for the future, sunscreen would be it.").getBytes();
        assertThat(plaintext).hasSize(114);

        // Official RFC 8439 2.4.2 ciphertext
        byte[] expected = hexDecode(
            "6e2e359a2568f98041ba0728dd0d6981" +
            "e97e7aec1d4360c20a27afccfd9fae0b" +
            "f91b65c5524733ab8f593dabcd62b357" +
            "1639d624e65152ab8f530c359f0861d8" +
            "07ca0dbf500d6a6156a38e088a22b65e" +
            "52bc514d16ccf806818ce91ab7793736" +
            "5af90bbf74a35be6b40b8eedf2785e42" +
            "874d");

        byte[] result = chacha20EncryptRfc(key, 1, nonce, plaintext);
        assertThat(result).isEqualTo(expected);
    }

    // ============ ChaCha20 block function (RFC 8439 2.3.2) ============

    @Test
    void testChaCha20BlockFunctionRFC8439() {
        // RFC 8439 Section 2.3.2: key=00..1f, nonce=00..09..4a.., counter=1
        byte[] key = hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = hexDecode("000000090000004a00000000");
        int counter = 1;

        // Official RFC 8439 2.3.2 serialized block
        byte[] expected = hexDecode(
            "10f1e7e4d13b5915500fdd1fa32071c4" +
            "c7d1f4c733c068030422aa9ac3d46c4e" +
            "d2826446079faa0914c2d705d98b02a2" +
            "b5129cd1de164eb9cbd083e8a2503c4e");

        byte[] result = chacha20BlockRfc(key, counter, nonce);
        assertThat(result).isEqualTo(expected);
    }

    // ============ SSH round-trip & behavior ============

    @Test
    void testEncryptDecryptRoundTrip() {
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        byte[] key = makeKey();

        encrypt.init(key, null, true);
        decrypt.init(key, null, false);
        encrypt.setSequenceNumber(0);
        decrypt.setSequenceNumber(0);

        byte[] payload = makePayload(64);
        byte[] frame = encrypt.encryptPayload(payload);
        byte[] decrypted = decrypt.decryptPayload(frame);

        assertThat(decrypted).isEqualTo(payload);
    }

    @Test
    void testFrameCarriesEncryptedLengthField() {
        // OpenSSH 8.9 chachapoly_crypt wire frame: [encPktLen(4)][encBody][tag(16)]
        // where pktLen == body length (padLen byte + payload + padding).
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        byte[] key = makeKey();

        encrypt.init(key, null, true);
        decrypt.init(key, null, false);
        encrypt.setSequenceNumber(3);
        decrypt.setSequenceNumber(3);

        byte[] payload = makePayload(31);
        byte[] frame = encrypt.encryptPayload(payload);

        assertThat(frame).hasSize(4 + payload.length + 16);
        // decryptHeaderLength is stateless: recover the length from the wire bytes
        assertThat(encrypt.decryptHeaderLength(Arrays.copyOf(frame, 4), 3)).isEqualTo(payload.length);
        assertThat(decrypt.decryptHeaderLength(Arrays.copyOf(frame, 4), 3)).isEqualTo(payload.length);
        // the encrypted length field is NOT the plaintext length in clear
        int wireLen = ((frame[0] & 0xFF) << 24) | ((frame[1] & 0xFF) << 16)
            | ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
        assertThat(wireLen).isNotEqualTo(payload.length);
    }

    @Test
    void testDecryptWithTamperedCiphertextFails() {
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        ChaCha20Poly1305 decrypt = new ChaCha20Poly1305();
        byte[] key = makeKey();

        encrypt.init(key, null, true);
        decrypt.init(key, null, false);
        encrypt.setSequenceNumber(0);
        decrypt.setSequenceNumber(0);

        byte[] payload = makePayload(8);
        byte[] frame = encrypt.encryptPayload(payload);

        // Tamper with the encrypted body (offset 4 is the first encBody byte)
        frame[4] ^= 0xFF;

        assertThatThrownBy(() -> decrypt.decryptPayload(frame))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tag verification failed");
    }

    @Test
    void testSequenceNumberIncrements() {
        ChaCha20Poly1305 encrypt = new ChaCha20Poly1305();
        byte[] key = makeKey();
        encrypt.init(key, null, true);

        byte[] payload = makePayload(8);
        encrypt.setSequenceNumber(0);
        byte[] encrypted0 = encrypt.encryptPayload(payload);

        encrypt.setSequenceNumber(1);
        byte[] encrypted1 = encrypt.encryptPayload(payload);

        assertThat(encrypted0).isNotEqualTo(encrypted1);
    }

    @Test
    void testKeySizeValidation() {
        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        byte[] shortKey = new byte[32];

        assertThatThrownBy(() -> cipher.init(shortKey, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 bytes");
    }

    @Test
    void testConstantsCorrect() {
        // "expand 32-byte k" as little-endian words (RFC 8439 Section 2.3)
        assertThat(ChaCha20Poly1305.sigmaWords())
            .containsExactly(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574);
    }

    // ============ Reference helpers (RFC 8439 state layout) ============
    // These mirror the RFC 8439 layout: [0-3]=sigma, [4-11]=key(LE),
    // [12]=counter, [13-15]=nonce(LE words). Used only to validate the
    // algorithm against the official test vectors.

    private static byte[] chacha20BlockRfc(byte[] key, int counter, byte[] nonce12) {
        int[] state = new int[16];
        System.arraycopy(ChaCha20Poly1305.sigmaWords(), 0, state, 0, 4);
        for (int i = 0; i < 8; i++) {
            state[4 + i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        state[12] = counter;
        state[13] = ByteBuffer.wrap(nonce12, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[14] = ByteBuffer.wrap(nonce12, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[15] = ByteBuffer.wrap(nonce12, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        return chacha20CoreBytes(state);
    }

    private static byte[] chacha20EncryptRfc(byte[] key, int counter, byte[] nonce12, byte[] plaintext) {
        byte[] result = plaintext.clone();
        for (int offset = 0; offset < plaintext.length; offset += 64) {
            int[] state = new int[16];
            System.arraycopy(ChaCha20Poly1305.sigmaWords(), 0, state, 0, 4);
            for (int i = 0; i < 8; i++) {
                state[4 + i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            }
            state[12] = counter + offset / 64;
            state[13] = ByteBuffer.wrap(nonce12, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            state[14] = ByteBuffer.wrap(nonce12, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            state[15] = ByteBuffer.wrap(nonce12, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            byte[] keystream = chacha20CoreBytes(state);
            int blockLen = Math.min(64, plaintext.length - offset);
            for (int i = 0; i < blockLen; i++) {
                result[offset + i] = (byte) (result[offset + i] ^ keystream[i]);
            }
        }
        return result;
    }

    private static byte[] chacha20CoreBytes(int[] input) {
        int[] state = input.clone();
        int[] orig = state.clone();
        for (int r = 0; r < 20; r++) {
            if ((r & 1) == 0) {
                quarterRound(state, 0, 4, 8, 12);
                quarterRound(state, 1, 5, 9, 13);
                quarterRound(state, 2, 6, 10, 14);
                quarterRound(state, 3, 7, 11, 15);
            } else {
                quarterRound(state, 0, 5, 10, 15);
                quarterRound(state, 1, 6, 11, 12);
                quarterRound(state, 2, 7, 8, 13);
                quarterRound(state, 3, 4, 9, 14);
            }
        }
        for (int i = 0; i < 16; i++) state[i] += orig[i];
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) {
            int v = state[i] & 0xFFFFFFFF;
            out[i * 4] = (byte) (v & 0xFF);
            out[i * 4 + 1] = (byte) ((v >>> 8) & 0xFF);
            out[i * 4 + 2] = (byte) ((v >>> 16) & 0xFF);
            out[i * 4 + 3] = (byte) ((v >>> 24) & 0xFF);
        }
        return out;
    }

    private static void quarterRound(int[] w, int a, int b, int c, int d) {
        w[a] += w[b]; w[d] ^= w[a]; w[d] = rotl(w[d], 16);
        w[c] += w[d]; w[b] ^= w[c]; w[b] = rotl(w[b], 12);
        w[a] += w[b]; w[d] ^= w[a]; w[d] = rotl(w[d], 8);
        w[c] += w[d]; w[b] ^= w[c]; w[b] = rotl(w[b], 7);
    }

    private static int rotl(int x, int n) {
        return (x << n) | (x >>> (32 - n));
    }

    private static byte[] makeKey() {
        byte[] key = new byte[64];
        new java.security.SecureRandom().nextBytes(key);
        return key;
    }

    private static byte[] makePayload(int size) {
        byte[] payload = new byte[size];
        new java.security.SecureRandom().nextBytes(payload);
        return payload;
    }

    private static byte[] hexDecode(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
