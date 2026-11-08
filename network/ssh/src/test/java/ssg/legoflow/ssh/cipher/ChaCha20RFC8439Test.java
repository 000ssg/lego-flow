package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class ChaCha20RFC8439Test {
    @Test
    void testRFC8439ChaCha20TestVector() {
        // RFC 8439 Section 2.3.2 test vector
        // Note: ChaCha20-Poly1305 requires 64 bytes (32 for ChaCha20 + 32 for Poly1305)
        byte[] key = hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
                               "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = hexDecode("000000090000004a00000000");
        byte[] plaintext = new byte[0];

        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        cipher.init(key, nonce, true);

        // Encrypt empty plaintext to get keystream
        byte[] encrypted = cipher.encryptPayload(plaintext);

        // For empty plaintext, encrypted should be just the tag (16 bytes)
        System.err.println("[CHACHA20-TEST] encrypted length=" + encrypted.length);
        System.err.println("[CHACHA20-TEST] encrypted=" + bytesToHex(encrypted));
    }

    private static byte[] hexDecode(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return result;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
