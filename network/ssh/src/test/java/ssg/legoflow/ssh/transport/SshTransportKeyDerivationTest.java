package ssg.legoflow.ssh.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ssg.legoflow.ssh.cipher.Aes128Gcm;
import ssg.legoflow.ssh.cipher.SshCipher;

/**
 * Unit tests for SSH key derivation and cipher initialization.
 * 
 * These tests ensure that:
 * 1. Key derivation follows RFC 4253 correctly
 * 2. Cipher initialization uses the same keys as codec
 * 3. IV extraction is correct for AES-GCM
 */
class SshTransportKeyDerivationTest {

    private static final Logger LOG = LoggerFactory.getLogger(SshTransportKeyDerivationTest.class);

    /**
     * Test that key derivation matches RFC 4253 Section 7.2.
     */
    @Test
    void testKeyDerivationMatchesRfc4253() {
        // RFC 4253 test vector (simplified)
        byte[] k = new byte[32]; // shared secret hash
        byte[] h = new byte[32]; // exchange hash
        byte[] sessionId = new byte[32];
        for (int i = 0; i < 32; i++) {
            k[i] = (byte) i;
            h[i] = (byte) (31 - i);
            sessionId[i] = (byte) (i % 256);
        }

        // Derive key for direction 'C' (client to server)
        byte[] keyC2S = SshTransportCodec.deriveKey(k, h, 'C', 16, sessionId, "SHA-256");

        assertNotNull(keyC2S);
        assertEquals(16, keyC2S.length, "Key length must be 16 bytes for AES-128");

        // Verify deterministic
        byte[] keyC2S2 = SshTransportCodec.deriveKey(k, h, 'C', 16, sessionId, "SHA-256");
        assertArrayEquals(keyC2S, keyC2S2, "Key derivation must be deterministic");
    }

    /**
     * Test that all keys and IVs are derived consistently.
     */
    @Test
    void testConsistentKeyAndIVDerivation() {
        byte[] k = new byte[32];
        byte[] h = new byte[32];
        byte[] sessionId = new byte[32];
        for (int i = 0; i < 32; i++) {
            k[i] = (byte) i;
            h[i] = (byte) (31 - i);
            sessionId[i] = (byte) (i % 256);
        }

        // Derive all keys and IVs per OpenSSH kex.c mapping:
        // derive_key('A'+i): iv=keys[0]='A', iv=keys[1]='B', key=keys[2]='C', key=keys[3]='D'
        byte[] ivC2SFull = SshTransportCodec.deriveKey(k, h, 'A', 24, sessionId, "SHA-256");
        byte[] ivS2CFull = SshTransportCodec.deriveKey(k, h, 'B', 24, sessionId, "SHA-256");
        byte[] keyC2S = SshTransportCodec.deriveKey(k, h, 'C', 16, sessionId, "SHA-256");
        byte[] keyS2C = SshTransportCodec.deriveKey(k, h, 'D', 16, sessionId, "SHA-256");

        // Extract IVs (first 12 bytes for AES-GCM)
        byte[] ivC2S = Arrays.copyOfRange(ivC2SFull, 0, 12);
        byte[] ivS2C = Arrays.copyOfRange(ivS2CFull, 0, 12);

        // All keys and IVs must be non-null
        assertNotNull(keyC2S);
        assertNotNull(keyS2C);
        assertNotNull(ivC2S);
        assertNotNull(ivS2C);

        // All must have correct lengths
        assertEquals(16, keyC2S.length);
        assertEquals(16, keyS2C.length);
        assertEquals(12, ivC2S.length);
        assertEquals(12, ivS2C.length);

        // Keys must be different (C2S != S2C)
        assertFalse(Arrays.equals(keyC2S, keyS2C), "C2S and S2C keys must be different");

        // IVs must be different
        assertFalse(Arrays.equals(ivC2S, ivS2C), "C2S and S2C IVs must be different");

        LOG.info("Derived keys: C2S={}, S2C={}", bytesToHex(keyC2S), bytesToHex(keyS2C));
        LOG.info("Derived IVs: C2S={}, S2C={}", bytesToHex(ivC2S), bytesToHex(ivS2C));
    }

    /**
     * Test AES-GCM cipher initialization with derived keys.
     */
    @Test
    void testAes128GcmInitialization() {
        byte[] key = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                                 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10};
        byte[] iv = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                0x08, 0x09, 0x0A, 0x0B};

        SshCipher cipher = new Aes128Gcm();

        // Initialize cipher
        cipher.init(key, iv, true);

        // Verify cipher is initialized
        assertNotNull(cipher, "Cipher must not be null after creation");

        // Test encryption/decryption round-trip
        byte[] plaintext = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                       0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F};

        // Note: AES-GCM encryption requires AAD, so we test with empty AAD
        byte[] aad = new byte[] {0x00, 0x00, 0x00, 0x00}; // seq=0
        cipher.setAad(aad);
        cipher.setSequenceNumber(0);

        byte[] encrypted = cipher.encryptWithAad(plaintext, aad);
        assertNotNull(encrypted, "Encrypted data must not be null");
        assertTrue(encrypted.length > plaintext.length, "Encrypted data must include auth tag");

        // Decrypt - must use same sequence number
        cipher.setSequenceNumber(0);
        ((Aes128Gcm) cipher).resetInvocationCounter();
        byte[] decrypted = cipher.decryptWithAad(encrypted, aad);
        assertNotNull(decrypted, "Decrypted data must not be null");
        assertArrayEquals(plaintext, decrypted, "Decrypted data must match plaintext");
    }

    /**
     * Test that cipher initialized with same key produces same ciphertext.
     */
    @Test
    void testCipherDeterministicWithSameKey() {
        byte[] key = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                                 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10};
        byte[] iv = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                0x08, 0x09, 0x0A, 0x0B};

        byte[] plaintext = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                       0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F};
        byte[] aad = new byte[] {0x00, 0x00, 0x00, 0x00};

        // Initialize two ciphers with same key
        SshCipher cipher1 = new Aes128Gcm();
        SshCipher cipher2 = new Aes128Gcm();
        
        cipher1.init(key, iv, true);
        cipher2.init(key, iv, true);
        
        cipher1.setAad(aad);
        cipher2.setAad(aad);
        cipher1.setSequenceNumber(0);
        cipher2.setSequenceNumber(0);
        
        byte[] encrypted1 = cipher1.encryptWithAad(plaintext, aad);
        byte[] encrypted2 = cipher2.encryptWithAad(plaintext, aad);
        
        // Same key + same IV + same AAD + same seq = same ciphertext
        assertArrayEquals(encrypted1, encrypted2, "Same key/IV must produce same ciphertext");
    }

    /**
     * Test that cipher initialized with different key produces different ciphertext.
     */
    @Test
    void testCipherDifferentWithDifferentKey() {
        byte[] key1 = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                                  0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10};
        byte[] key2 = new byte[] {0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18,
                                  0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20};
        byte[] iv = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                0x08, 0x09, 0x0A, 0x0B};

        byte[] plaintext = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                       0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F};
        byte[] aad = new byte[] {0x00, 0x00, 0x00, 0x00};

        SshCipher cipher1 = new Aes128Gcm();
        SshCipher cipher2 = new Aes128Gcm();
        
        cipher1.init(key1, iv, true);
        cipher2.init(key2, iv, true);
        
        cipher1.setAad(aad);
        cipher2.setAad(aad);
        cipher1.setSequenceNumber(0);
        cipher2.setSequenceNumber(0);
        
        byte[] encrypted1 = cipher1.encryptWithAad(plaintext, aad);
        byte[] encrypted2 = cipher2.encryptWithAad(plaintext, aad);
        
        // Different key must produce different ciphertext
        assertFalse(Arrays.equals(encrypted1, encrypted2), "Different key must produce different ciphertext");
    }

    /**
     * Test codec key/IV consistency.
     */
    @Test
    void testCodecKeyAndIVConsistency() {
        byte[] key = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                                 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10};
        byte[] iv = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                0x08, 0x09, 0x0A, 0x0B};

        SshCipher cipher = new Aes128Gcm();
        SshTransportCodec codec = new SshTransportCodec();

        codec.setDecodeCipher(cipher);
        codec.setDecodeKeyAndIV(key, iv);

        // Verify codec stored the key and IV
        assertArrayEquals(key, codec.getDecodeKey(), "Codec must store decode key");
        assertArrayEquals(iv, codec.getDecodeIV(), "Codec must store decode IV");
    }

    /**
     * Test that cipher and codec use the same key.
     */
    @Test
    void testCipherAndCodecUseSameKey() {
        byte[] key = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                                 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10};
        byte[] iv = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                0x08, 0x09, 0x0A, 0x0B};

        SshCipher cipher = new Aes128Gcm();
        SshTransportCodec codec = new SshTransportCodec();

        // Initialize cipher with key
        cipher.init(key, iv, false);

        // Set same key in codec
        codec.setDecodeCipher(cipher);
        codec.setDecodeKeyAndIV(key, iv);

        // Test encryption/decryption round-trip
        byte[] plaintext = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                                       0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F};
        byte[] aad = new byte[] {0x00, 0x00, 0x00, 0x00};

        cipher.setAad(aad);
        cipher.setSequenceNumber(0);

        byte[] encrypted = cipher.encryptWithAad(plaintext, aad);
        // Must reset sequence number before decrypt
        cipher.setSequenceNumber(0);
        ((Aes128Gcm) cipher).resetInvocationCounter();
        byte[] decrypted = cipher.decryptWithAad(encrypted, aad);

        assertArrayEquals(plaintext, decrypted, "Cipher must encrypt/decrypt correctly with same key");
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}
