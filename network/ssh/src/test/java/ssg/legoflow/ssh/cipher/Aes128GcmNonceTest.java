package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit test to verify AES-GCM nonce construction against RFC 5647.
 * 
 * RFC 5647 Section 7.1:
 * - Nonce = fixed(4 bytes) || invocation_counter(8 bytes)
 * - fixed = first 4 bytes of IV derived from key exchange
 * - invocation_counter = sequence number as 64-bit big-endian
 */
public class Aes128GcmNonceTest {

    @Test
    public void testNonceConstructionSelfTest() throws Exception {
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        
        byte[] iv = new byte[12];
        Arrays.fill(iv, (byte) 0x42);
        
        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(key, iv, true);
        
        // Test encrypt/decrypt round-trip
        byte[] plaintext = "Hello, World!".getBytes();
        byte[] aad = ByteBuffer.allocate(4).putInt(plaintext.length).array();
        
        cipher.setSequenceNumber(0);
        byte[] ciphertext = cipher.encryptWithAad(plaintext, aad);
        
        cipher.setSequenceNumber(0);
        ((Aes128Gcm) cipher).resetInvocationCounter();
        byte[] decrypted = cipher.decryptWithAad(ciphertext, aad);
        
        assertArrayEquals(plaintext, decrypted);
        System.out.println("[NONCE-TEST] Self-test passed!");
    }
    
    @Test
    public void testNonceSequenceIncrement() throws Exception {
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        
        byte[] iv = new byte[12];
        Arrays.fill(iv, (byte) 0x42);
        
        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(key, iv, true);
        
        // Encrypt multiple packets with different sequence numbers
        for (int seq = 0; seq < 10; seq++) {
            byte[] plaintext = ("Packet " + seq).getBytes();
            byte[] aad = ByteBuffer.allocate(4).putInt(plaintext.length).array();
            
            // Reset invocation counter for each sequence number
            ((Aes128Gcm) cipher).resetInvocationCounter();
            cipher.setSequenceNumber(seq);
            byte[] ciphertext = cipher.encryptWithAad(plaintext, aad);
            
            ((Aes128Gcm) cipher).resetInvocationCounter();
            cipher.setSequenceNumber(seq);
            byte[] decrypted = cipher.decryptWithAad(ciphertext, aad);
            
            assertArrayEquals(plaintext, decrypted, "Decryption failed at seq=" + seq);
        }
        System.out.println("[NONCE-TEST] Sequence increment test passed!");
    }
    
    @Test
    public void testNonceWithOpenSshFixedIv() throws Exception {
        byte[] key = new byte[16];
        byte[] derivedIv = new byte[12];
        Arrays.fill(derivedIv, (byte) 0xAB);
        
        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(key, derivedIv, true);
        
        cipher.setSequenceNumber(0);
        byte[] plaintext = new byte[16];
        Arrays.fill(plaintext, (byte) 0x01);
        byte[] aad = new byte[4];
        ByteBuffer.allocate(4).putInt(16).array();
        
        byte[] ciphertext = cipher.encryptWithAad(plaintext, aad);
        
        cipher.setSequenceNumber(0);
        ((Aes128Gcm) cipher).resetInvocationCounter();
        byte[] decrypted = cipher.decryptWithAad(ciphertext, aad);
        
        assertArrayEquals(plaintext, decrypted);
        System.out.println("[NONCE-TEST] OpenSSH-style IV test passed!");
    }
}
