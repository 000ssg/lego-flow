package ssg.legoflow.ssh.cipher;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.Test;

/**
 * RFC 8439 test vectors for ChaCha20.
 *
 * <p>Verifies the core ChaCha20 implementation against the official
 * test vectors from RFC 8439 Sections 2.3.2 and 2.4.2.
 *
 * <p>State layout (RFC 8439):
 * <pre>
 *   [0..3]   = constants ("expand 32-byte k")
 *   [4..11]  = key (8 little-endian words)
 *   [12]     = counter (little-endian)
 *   [13..15] = nonce (3 little-endian words from 12-byte nonce)
 * </pre>
 *
 * @since 0.1.0
 */
public class ChaCha20RFC8439PureTest {
    private static final int[] CONSTANTS = {
        0x61707865, 0x3320646e, 0x79622d32, 0x6b206574  // "expand 32-byte k"
    };

    // -------------------------------------------------------------------------
    // Explicit byte-order conversion methods (verified)
    // -------------------------------------------------------------------------

    /**
     * Reads a 32-bit integer from bytes at the given offset in little-endian order.
     *
     * <p>Verification: readIntLE(0x00000001) = 0x01000000, readIntLE(0x03020100) = 0x00010203
     */
    static int readIntLE(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF)      ) |
               ((bytes[offset + 1] & 0xFF) <<  8) |
               ((bytes[offset + 2] & 0xFF) << 16) |
               ((bytes[offset + 3] & 0xFF) << 24);
    }

    /**
     * Writes a 32-bit integer to bytes at the given offset in little-endian order.
     *
     * <p>Verification: writeIntLE(0x01020304) -> bytes [0x04, 0x03, 0x02, 0x01]
     */
    static void writeIntLE(byte[] bytes, int offset, int value) {
        bytes[offset]     = (byte) (value & 0xFF);
        bytes[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        bytes[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        bytes[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    /**
     * Reads a 32-bit integer from bytes at the given offset in big-endian order.
     */
    static int readIntBE(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24) |
               ((bytes[offset + 1] & 0xFF) << 16) |
               ((bytes[offset + 2] & 0xFF) <<  8) |
               ((bytes[offset + 3] & 0xFF)      );
    }

    /**
     * Writes a 32-bit integer to bytes at the given offset in big-endian order.
     */
    static void writeIntBE(byte[] bytes, int offset, int value) {
        bytes[offset]     = (byte) ((value >>> 24) & 0xFF);
        bytes[offset + 1] = (byte) ((value >>> 16) & 0xFF);
        bytes[offset + 2] = (byte) ((value >>> 8) & 0xFF);
        bytes[offset + 3] = (byte) (value & 0xFF);
    }

    // -------------------------------------------------------------------------
    // Test vectors
    // -------------------------------------------------------------------------

    @Test
    void testRFC8439CoreTestVector() {
        // RFC 8439 Section 2.3.2 core function test vector
        // Input state as specified in RFC (all little-endian words):
        int[] input = {
            0x61707865, 0x3320646e, 0x79622d32, 0x6b206574,  // constants
            0x03020100, 0x07060504, 0x0b0a0908, 0x0f0e0d0c,  // key words (LE)
            0x13121110, 0x17161514, 0x1b1a1918, 0x1f1e1d1c,  // key words (LE)
            0x00000001, 0x00000000, 0x4a000000, 0x00000000   // counter=1, nonce words
        };

        // Expected output from RFC 8439 Section 2.3.2 (little-endian words):
        int[] expected = {
            0xf3514f22, 0xe1d91b40, 0x6f27de2f, 0xed1d63b8,
            0x821f138c, 0xe2062c3d, 0xecca4f7e, 0x78cff39e,
            0xa30a3b8a, 0x920a6072, 0xcd7479b5, 0x34932bed,
            0x40ba4c79, 0xcd343ec6, 0x4c2c21ea, 0xb7417df0
        };

        int[] output = chacha20Core(input);

        for (int i = 0; i < 16; i++) {
            assertThat(output[i])
                .as("Mismatch at state[%d]", i)
                .isEqualTo(expected[i]);
        }
    }

    @Test
    void testRFC8439EncryptionTestVector() {
        // RFC 8439 Section 2.4.2 test vector
        byte[] key = hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        // Nonce: 12 bytes (96-bit)
        // RFC 8439 Section 2.4.2: nonce = 000000000000004a00000000
        byte[] nonce = hexDecode("000000000000004a00000000");
        byte[] plaintext = ("Ladies and Gentlemen of the class of '99: If I could offer you only "
            + "one tip for the future, sunscreen would be it.").getBytes();
        assertThat(plaintext).hasSize(114);

        // Official RFC 8439 2.4.2 ciphertext (counter=1)
        byte[] expected = hexDecode(
            "6e2e359a2568f98041ba0728dd0d6981" +
            "e97e7aec1d4360c20a27afccfd9fae0b" +
            "f91b65c5524733ab8f593dabcd62b357" +
            "1639d624e65152ab8f530c359f0861d8" +
            "07ca0dbf500d6a6156a38e088a22b65e" +
            "52bc514d16ccf806818ce91ab7793736" +
            "5af90bbf74a35be6b40b8eedf2785e42" +
            "874d");

        byte[] result = chacha20Encrypt(key, 1, nonce, plaintext);
        assertThat(result).isEqualTo(expected);
    }

    // -------------------------------------------------------------------------
    // ChaCha20 implementation
    // -------------------------------------------------------------------------

    /**
     * Encrypts plaintext using ChaCha20 with the given key, counter, and nonce.
     *
     * <p>State layout per RFC 8439:
     * <ul>
     *   <li>state[0..3] = constants</li>
     *   <li>state[4..11] = key (8 LE words)</li>
     *   <li>state[12] = counter (LE)</li>
     *   <li>state[13..15] = nonce words (LE)</li>
     * </ul>
     */
    private static byte[] chacha20Encrypt(byte[] key, int counter, byte[] nonce, byte[] plaintext) {
        int[] state = new int[16];

        // Load constants
        System.arraycopy(CONSTANTS, 0, state, 0, 4);

        // Load key as little-endian words
        for (int i = 0; i < 8; i++) {
            state[4 + i] = readIntLE(key, i * 4);
        }

        // Set counter and nonce (all little-endian)
        state[12] = counter;
        state[13] = readIntLE(nonce, 0);   // nonce[0..3] as LE
        state[14] = readIntLE(nonce, 4);   // nonce[4..7] as LE
        state[15] = readIntLE(nonce, 8);   // nonce[8..11] as LE

        byte[] result = plaintext.clone();
        for (int offset = 0; offset < plaintext.length; offset += 64) {
            int[] output = chacha20Core(state.clone());
            byte[] keystream = stateToBytes(output);
            int blockLen = Math.min(64, plaintext.length - offset);
            for (int i = 0; i < blockLen; i++) {
                result[offset + i] = (byte) (plaintext[offset + i] ^ keystream[i]);
            }
            // Increment counter
            state[12]++;
        }
        return result;
    }

    /**
     * Core ChaCha20 function: 20 rounds of quarter rounds.
     */
    private static int[] chacha20Core(int[] input) {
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
        for (int i = 0; i < 16; i++) {
            state[i] += orig[i];
        }
        return state;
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

    /**
     * Converts state to bytes in little-endian order.
     */
    private static byte[] stateToBytes(int[] state) {
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) {
            writeIntLE(out, i * 4, state[i]);
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static byte[] hexDecode(String hex) {
        hex = hex.replaceAll("\\s+", "");
        if (hex.length() % 2 != 0) {
            hex = "0" + hex;
        }
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
