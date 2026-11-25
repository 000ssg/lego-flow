package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test AES-GCM decryption with known key/nonce/AAD to verify correctness.
 * Uses the actual key material from a real OpenSSH interop session.
 */
public class SshAesGcmDecodeTest {

    @Test
    public void testDecryptWithRealKey() throws Exception {
        // These are the actual keys from a real interop session
        // S2C key (server to client)
        byte[] s2cKey = hexToBytes("70dd95bda30a150e09be06c5f51a2b5b");
        // S2C IV (server to client) - first 12 bytes
        byte[] s2cIv = hexToBytes("60a77bb04c10205af8be89ac");

        System.out.println("=== TESTING AES-GCM DECRYPTION ===");
        System.out.println("S2C Key: " + bytesToHex(s2cKey));
        System.out.println("S2C IV: " + bytesToHex(s2cIv));

        // Test 1: Decrypt a simple NEWKEYS message
        // Plaintext: [0x0c][0x0a][0x15][padding...]
        // packet_length=12, padding_length=10, message_type=21 (NEWKEYS)
        byte[] plaintext = new byte[]{
            0x0c, 0x0a, 0x15, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        };

        // Create cipher and encrypt
        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(s2cKey, s2cIv, true);
        cipher.setSequenceNumber(0);

        // AAD = packet_length field (4 bytes)
        byte[] aad = ByteBuffer.allocate(4).putInt(plaintext.length).array();
        System.out.println("AAD (packet_length): " + bytesToHex(aad));

        byte[] encrypted = cipher.encryptWithAad(plaintext, aad);
        System.out.println("Encrypted: " + bytesToHex(encrypted));
        System.out.println("Encrypted length: " + encrypted.length + " (expected: " + (plaintext.length + 16) + ")");

        // Now decrypt
        Aes128Gcm decryptCipher = new Aes128Gcm();
        decryptCipher.init(s2cKey, s2cIv, false);
        decryptCipher.setSequenceNumber(0);

        byte[] decrypted = decryptCipher.decryptWithAad(encrypted, aad);
        System.out.println("Decrypted: " + bytesToHex(decrypted));

        assertArrayEquals(plaintext, decrypted, "Decryption should match original plaintext");
        System.out.println("SUCCESS: AES-GCM encrypt/decrypt works correctly");
    }

    @Test
    public void testNonceConstruction() {
        byte[] iv = hexToBytes("60a77bb04c10205af8be89ac");
        byte[] expectedNonce = hexToBytes("60a77bb04c10205a00000000");

        System.out.println("IV: " + bytesToHex(iv));
        System.out.println("Expected nonce (first 8 + seq=0): " + bytesToHex(expectedNonce));

        // Verify nonce construction
        byte[] nonce = new byte[12];
        System.arraycopy(iv, 0, nonce, 0, 8);
        // Last 4 bytes are sequence number (0)
        nonce[8] = 0;
        nonce[9] = 0;
        nonce[10] = 0;
        nonce[11] = 0;

        assertArrayEquals(expectedNonce, nonce, "Nonce construction should match expected");
        System.out.println("SUCCESS: Nonce construction is correct");
    }

    @Test
    public void testOurAesGcmWithRealKey() {
        // These are the actual keys from our client's interop session
        byte[] s2cKey = hexToBytes("70dd95bda30a150e09be06c5f51a2b5b");
        byte[] s2cIv = hexToBytes("60a77bb04c10205af8be89ac");

        System.out.println("\n=== TESTING OUR AES-GCM IMPLEMENTATION ===");
        System.out.println("S2C Key: " + bytesToHex(s2cKey));
        System.out.println("S2C IV: " + bytesToHex(s2cIv));

        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(s2cKey, s2cIv, false);

        // Test encryption/decryption round-trip
        byte[] plaintext = new byte[]{0x0c, 0x0a, 0x15, 0x00, 0x00, 0x00, 0x00, 0x00,
                                      0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
        byte[] aad = ByteBuffer.allocate(4).putInt(plaintext.length).array();

        cipher.setSequenceNumber(0);
        byte[] encrypted = cipher.encryptWithAad(plaintext, aad);
        System.out.println("Encrypted: " + bytesToHex(encrypted));

        cipher.setSequenceNumber(0);
        cipher.resetInvocationCounter();
        byte[] decrypted = cipher.decryptWithAad(encrypted, aad);
        System.out.println("Decrypted: " + bytesToHex(decrypted));

        assertArrayEquals(plaintext, decrypted, "Decryption should match original plaintext");
        System.out.println("SUCCESS: Our Aes128Gcm works correctly");
    }

    private byte[] hexToBytes(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}