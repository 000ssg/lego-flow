package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test AES-128-GCM cipher directly without SSH protocol.
 * Verifies encrypt/decrypt round-trip works correctly.
 */
public class SshAesGcmRoundTripTest {

    @Test
    public void testEncryptDecryptRoundTrip() {
        Aes128Gcm encryptCipher = new Aes128Gcm();
        Aes128Gcm decryptCipher = new Aes128Gcm();

        // Same key and IV for both
        byte[] key = new byte[] {
            (byte)0x00, (byte)0x01, (byte)0x02, (byte)0x03, (byte)0x04, (byte)0x05, (byte)0x06, (byte)0x07,
            (byte)0x08, (byte)0x09, (byte)0x0a, (byte)0x0b, (byte)0x0c, (byte)0x0d, (byte)0x0e, (byte)0x0f
        };
        byte[] iv = new byte[] {
            (byte)0x00, (byte)0x01, (byte)0x02, (byte)0x03, (byte)0x04, (byte)0x05, (byte)0x06, (byte)0x07,
            (byte)0x08, (byte)0x09, (byte)0x0a, (byte)0x0b
        };

        encryptCipher.init(key, iv, true);
        decryptCipher.init(key, iv, false);

        // Test packet: [pktLen=1][padLen=0][msg=0x21] = 3 bytes payload
        byte[] packet = new byte[] { (byte)0x01, (byte)0x00, (byte)0x21 };
        byte[] aad = new byte[] { (byte)0x00, (byte)0x00, (byte)0x00, (byte)0x03 };

        byte[] encrypted = encryptCipher.encryptWithAad(packet, aad);
        System.err.println("[TEST] Encrypted: " + bytesToHex(encrypted) + " len=" + encrypted.length);

        byte[] decrypted = decryptCipher.decryptWithAad(encrypted, aad);
        System.err.println("[TEST] Decrypted: " + bytesToHex(decrypted) + " len=" + decrypted.length);

        assertArrayEquals(packet, decrypted, "Decrypted packet should match original");
        System.out.println("PASS: AES-GCM encrypt/decrypt round-trip works");
    }

    @Test
    public void testClientServerCycle() {
        // Simulate client-to-server and server-to-client ciphers
        Aes128Gcm c2sCipher = new Aes128Gcm();
        Aes128Gcm s2cCipher = new Aes128Gcm();

        byte[] c2sKey = new byte[] {
            (byte)0x4a, (byte)0x68, (byte)0x9f, (byte)0x2e, (byte)0x1d, (byte)0xc3, (byte)0x7b, (byte)0x5a,
            (byte)0x8e, (byte)0x0f, (byte)0x3c, (byte)0x91, (byte)0x2b, (byte)0x7d, (byte)0x4e, (byte)0x6c
        };
        byte[] c2sIv = new byte[] {
            (byte)0x11, (byte)0x22, (byte)0x33, (byte)0x44, (byte)0x55, (byte)0x66, (byte)0x77, (byte)0x88,
            (byte)0x99, (byte)0xaa, (byte)0xbb, (byte)0xcc
        };
        byte[] s2cKey = new byte[] {
            (byte)0xff, (byte)0xee, (byte)0xdd, (byte)0xcc, (byte)0xbb, (byte)0xaa, (byte)0x99, (byte)0x88,
            (byte)0x77, (byte)0x66, (byte)0x55, (byte)0x44, (byte)0x33, (byte)0x22, (byte)0x11, (byte)0x00
        };
        byte[] s2cIv = new byte[] {
            (byte)0x0f, (byte)0x1e, (byte)0x2d, (byte)0x3c, (byte)0x4b, (byte)0x5a, (byte)0x69, (byte)0x78,
            (byte)0x87, (byte)0x96, (byte)0xa5, (byte)0xb4
        };

        c2sCipher.init(c2sKey, c2sIv, true);
        s2cCipher.init(s2cKey, s2cIv, false);

        // Client sends to server (C2S): client encrypts with C2S key, server decrypts with C2S key
        byte[] clientToServer = new byte[] { (byte)0x01, (byte)0x00, (byte)0x21 };
        byte[] aad = new byte[] { (byte)0x00, (byte)0x00, (byte)0x00, (byte)0x03 };

        byte[] encrypted = c2sCipher.encryptWithAad(clientToServer, aad);
        System.err.println("[TEST] C2S encrypted: " + bytesToHex(encrypted));

        // Server decrypts with C2S key (same key client used to encrypt)
        Aes128Gcm serverDecryptCipher = new Aes128Gcm();
        serverDecryptCipher.init(c2sKey, c2sIv, false);
        byte[] decrypted = serverDecryptCipher.decryptWithAad(encrypted, aad);
        System.err.println("[TEST] C2S decrypted: " + bytesToHex(decrypted));

        assertArrayEquals(clientToServer, decrypted);

        // Server sends to client (S2C): server encrypts with S2C key, client decrypts with S2C key
        byte[] serverToClient = new byte[] { (byte)0x01, (byte)0x00, (byte)0x21 };
        encrypted = s2cCipher.encryptWithAad(serverToClient, aad);
        System.err.println("[TEST] S2C encrypted: " + bytesToHex(encrypted));

        // Client decrypts with S2C key (same key server used to encrypt)
        Aes128Gcm clientDecryptCipher = new Aes128Gcm();
        clientDecryptCipher.init(s2cKey, s2cIv, false);
        decrypted = clientDecryptCipher.decryptWithAad(encrypted, aad);
        System.err.println("[TEST] S2C decrypted: " + bytesToHex(decrypted));

        assertArrayEquals(serverToClient, decrypted);

        System.out.println("PASS: Client-server cycle works");
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
