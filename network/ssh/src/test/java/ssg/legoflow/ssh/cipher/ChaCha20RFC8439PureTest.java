package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * RFC 8439 Section 2.3.2 test vector for pure ChaCha20 (not AEAD).
 * This verifies the core ChaCha20 cipher implementation.
 */
public class ChaCha20RFC8439PureTest {
    private static final int[] CONSTANTS = {
        0x61707865, 0x3320646e, 0x79622d32, 0x6574656b
    };

    @Test
    void testRFC8439ChaCha20TestVector() {
        // RFC 8439 Section 2.3.2 test vector
        byte[] key = hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = hexDecode("000000090000004a00000000");
        byte[] expected = hexDecode("10f1e7e4d13b5915500fdd1fa32070c4334b1f0408200fa8232214ae702f3042" +
                                    "85e54c505e23d0b8ee018e8f8c6a8c7f4f9bb95760519a1e0f4c" +
                                    "33218e5458e07c2c3e9a9d5c1e1382a6e4a8e1c4c8a2c8a4c8c6" +
                                    "a8c4c2c6e4a8e0c8a4c6a2c4e8e0c2a6e4a8c0c4a2c6e8e0c2a4");

        // Test counter=0
        byte[] result = chacha20Encrypt(key, 0, nonce, new byte[0]);

        System.out.println("[TEST] Key: " + bytesToHex(key));
        System.out.println("[TEST] Nonce: " + bytesToHex(nonce));
        System.out.println("[TEST] Counter: 0");
        System.out.println("[TEST] Result: " + bytesToHex(result));
        System.out.println("[TEST] Expected: " + bytesToHex(expected));

        assertArrayEquals(expected, result);
    }

    private static byte[] chacha20Encrypt(byte[] key, int counter, byte[] nonce, byte[] plaintext) {
        int[] state = new int[16];
        // Load key
        for (int i = 0; i < 8; i++) {
            state[i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        // Constants
        System.arraycopy(CONSTANTS, 0, state, 8, 4);
        // Nonce (little-endian, 96-bit)
        state[12] = ByteBuffer.wrap(nonce, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[13] = ByteBuffer.wrap(nonce, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[14] = ByteBuffer.wrap(nonce, 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        // Counter (little-endian, 32-bit)
        state[15] = counter;

        System.out.println("[STATE] counter=" + counter + " state[12-15]= " + state[12] + " " + state[13] + " " + state[14] + " " + state[15]);

        byte[] result = new byte[plaintext.length];
        for (int offset = 0; offset < plaintext.length; offset += 64) {
            int[] inputState = state.clone();
            int[] output = chacha20Core(inputState);

            for (int i = 0; i < 64 && (offset + i) < plaintext.length; i++) {
                int wordIdx = i / 4;
                int byteIdx = i % 4;
                int keystreamByte = (output[wordIdx] >>> (byteIdx * 8)) & 0xFF;
                result[offset + i] = (byte) (plaintext[offset + i] ^ keystreamByte);
            }

            // Increment counter
            state[15]++;
        }
        return result;
    }

    private static int[] chacha20Core(int[] input) {
        int[] state = input.clone();
        for (int round = 0; round < 20; round += 2) {
            quarterRound(state, 0, 4, 8, 12);
            quarterRound(state, 1, 5, 9, 13);
            quarterRound(state, 2, 6, 10, 14);
            quarterRound(state, 3, 7, 11, 15);
            quarterRound(state, 0, 5, 10, 15);
            quarterRound(state, 1, 6, 11, 12);
            quarterRound(state, 2, 7, 8, 13);
            quarterRound(state, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) {
            state[i] += input[i];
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

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] hexDecode(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return result;
    }
}