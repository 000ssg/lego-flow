package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class ChaCha20InteropDebugTest {
    private static final int[] CONSTANTS = {
        0x61707865, 0x3320646e, 0x79622d32, 0x6574656b
    };

    @Test
    void testChaCha20StateForInterop() {
        // Use the actual values from the interop debug output
        byte[] key = hexDecode("f51a6c119df312dd80189c9314535366d352e4b33c35f58f6e8d8dc6b7d2d01c" +
                               "c9579e3f935e8b7ae4534ae120e205dc030b85d7ecc0c0cf862a0d2ea2c8e8cd");
        long nonce = 0x6ee7561a85ebe512L;

        // Test counter=1 (for enc_pktLen)
        int[] state = new int[16];
        for (int i = 0; i < 8; i++) {
            state[i] = ByteBuffer.wrap(key, i * 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        System.arraycopy(CONSTANTS, 0, state, 8, 4);
        state[12] = 1;
        state[13] = 0;
        state[14] = (int) (nonce >>> 32);
        state[15] = (int) (nonce & 0xFFFFFFFFL);

        System.out.println("[TEST] Key: " + bytesToHex(key));
        System.out.println("[TEST] Nonce: " + Long.toHexString(nonce));
        System.out.println("[TEST] Counter: 1");
        System.out.println("[TEST] State[12-15]: " + state[12] + " " + state[13] + " " + state[14] + " " + state[15]);
        System.out.println("[TEST] key0=" + Integer.toHexString(state[0]) + " key1=" + Integer.toHexString(state[1]));

        int[] output = chacha20Core(state);
        byte[] encLen = new byte[4];
        ByteBuffer.wrap(encLen).order(ByteOrder.LITTLE_ENDIAN).putInt(output[8]);
        System.out.println("[TEST] encLen (counter=1): " + bytesToHex(encLen));
        System.out.println("[TEST] Expected: 1234d9de (from debug)");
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
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}