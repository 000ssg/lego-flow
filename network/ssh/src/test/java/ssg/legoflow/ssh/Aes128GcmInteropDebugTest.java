package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

public class Aes128GcmInteropDebugTest {

    @Test
    public void testExactInteropScenario() throws Exception {
        byte[] s2cKey = hexToBytes("77 be 7a 8d 92 45 ba 6e fe e3 64 9e 38 3d 89 74");
        byte[] s2cIv = hexToBytes("5d dd 60 d3 85 8f 75 0e 87 55 34 3c");

        System.err.println("[DEBUG] S2C Key: " + Arrays.toString(s2cKey));
        System.err.println("[DEBUG] S2C IV: " + Arrays.toString(s2cIv));

        Aes128Gcm encryptCipher = new Aes128Gcm();
        Aes128Gcm decryptCipher = new Aes128Gcm();

        encryptCipher.init(s2cKey, s2cIv, true);
        decryptCipher.init(s2cKey, s2cIv, false);

        byte[] plaintext = new byte[304];
        plaintext[0] = 52;
        new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(plaintext, 1, 304));

        byte[] aad = new byte[]{0, 0, 1, 48};
        System.err.println("[DEBUG] AAD: " + Arrays.toString(aad));

        encryptCipher.setAad(aad);
        encryptCipher.setSequenceNumber(0);
        ((Aes128Gcm) encryptCipher).resetInvocationCounter();
        byte[] encrypted = encryptCipher.encrypt(plaintext);

        System.err.println("[DEBUG] Encrypted length: " + encrypted.length);
        System.err.println("[DEBUG] Encrypted first 16: " + Arrays.toString(Arrays.copyOf(encrypted, 16)));
        System.err.println("[DEBUG] Encrypted last 16: " + Arrays.toString(Arrays.copyOfRange(encrypted, encrypted.length - 16, encrypted.length)));

        decryptCipher.setAad(aad);
        decryptCipher.setSequenceNumber(0);
        ((Aes128Gcm) decryptCipher).resetInvocationCounter();
        byte[] decrypted = decryptCipher.decrypt(encrypted);

        System.err.println("[DEBUG] Decrypted length: " + decrypted.length);
        System.err.println("[DEBUG] Decrypted first byte: " + decrypted[0]);

        assertArrayEquals(plaintext, decrypted, "Encryption/decryption round-trip failed");
        System.err.println("[DEBUG] SUCCESS: Round-trip test passed!");
    }

    @Test
    public void testMultiplePackets() throws Exception {
        byte[] s2cKey = hexToBytes("77 be 7a 8d 92 45 ba 6e fe e3 64 9e 38 3d 89 74");
        byte[] s2cIv = hexToBytes("5d dd 60 d3 85 8f 75 0e 87 55 34 3c");

        Aes128Gcm encryptCipher = new Aes128Gcm();
        Aes128Gcm decryptCipher = new Aes128Gcm();

        encryptCipher.init(s2cKey, s2cIv, true);
        decryptCipher.init(s2cKey, s2cIv, false);

        byte[] aad = new byte[]{0, 0, 1, 48};

        for (int i = 0; i < 5; i++) {
            byte[] plaintext = new byte[304];
            plaintext[0] = 52;
            new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(plaintext, 1, 304));

            encryptCipher.setAad(aad);
            encryptCipher.setSequenceNumber(i);
            ((Aes128Gcm) encryptCipher).resetInvocationCounter();
            byte[] encrypted = encryptCipher.encrypt(plaintext);

            decryptCipher.setAad(aad);
            decryptCipher.setSequenceNumber(i);
            ((Aes128Gcm) decryptCipher).resetInvocationCounter();
            byte[] decrypted = decryptCipher.decrypt(encrypted);

            assertArrayEquals(plaintext, decrypted, "Packet " + i + " failed");
            System.err.println("[DEBUG] Packet " + i + " passed");
        }
    }

    @Test
    public void testNonceConstruction() throws Exception {
        byte[] s2cKey = hexToBytes("77 be 7a 8d 92 45 ba 6e fe e3 64 9e 38 3d 89 74");
        byte[] s2cIv = hexToBytes("5d dd 60 d3 85 8f 75 0e 87 55 34 3c");

        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(s2cKey, s2cIv, true);

        java.lang.reflect.Method method = Aes128Gcm.class.getDeclaredMethod("makeSeqNonce", long.class);
        method.setAccessible(true);

        byte[] nonce0 = (byte[]) method.invoke(cipher, 0L);
        byte[] nonce1 = (byte[]) method.invoke(cipher, 1L);
        byte[] nonce2 = (byte[]) method.invoke(cipher, 2L);

        System.err.println("[DEBUG] Nonce 0: " + Arrays.toString(nonce0));
        System.err.println("[DEBUG] Nonce 1: " + Arrays.toString(nonce1));
        System.err.println("[DEBUG] Nonce 2: " + Arrays.toString(nonce2));

        assertNotEquals(Arrays.toString(nonce0), Arrays.toString(nonce1), "Nonce 0 and 1 should be different");
        assertNotEquals(Arrays.toString(nonce1), Arrays.toString(nonce2), "Nonce 1 and 2 should be different");

        long counter0 = ByteBuffer.wrap(nonce0, 4, 8).getLong();
        long counter1 = ByteBuffer.wrap(nonce1, 4, 8).getLong();
        long counter2 = ByteBuffer.wrap(nonce2, 4, 8).getLong();

        assertEquals(counter1, counter0 + 1, "Nonce 1 should be nonce 0 + 1");
        assertEquals(counter2, counter1 + 1, "Nonce 2 should be nonce 1 + 1");

        System.err.println("[DEBUG] Nonce construction verified!");
    }

    private static byte[] hexToBytes(String hex) {
        hex = hex.replace(" ", "");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
