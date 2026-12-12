package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

public class Aes128GcmExactKeysTest {

    @Test
    public void testWithExactInteropKeys() throws Exception {
        // These are the EXACT keys from the interop test
        byte[] s2cKey = hexToBytes("dc 49 20 1d 2a ce 80 01 6a 8f f8 8f 2a 29 08 99");
        byte[] s2cIv = hexToBytes("c3 ac 5a f7 9f e6 07 a3 83 fe 20 fb");

        System.err.println("[TEST] S2C Key: " + Arrays.toString(s2cKey));
        System.err.println("[TEST] S2C IV: " + Arrays.toString(s2cIv));

        Aes128Gcm encryptCipher = new Aes128Gcm();
        Aes128Gcm decryptCipher = new Aes128Gcm();

        encryptCipher.init(s2cKey, s2cIv, true);
        decryptCipher.init(s2cKey, s2cIv, false);

        // Test packet: SSH_MSG_USERAUTH_SUCCESS (type 52) with padding
        byte[] plaintext = new byte[304];
        plaintext[0] = 52;
        new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(plaintext, 1, 304));

        // AAD is the plaintext packet length
        byte[] aad = new byte[]{0, 0, 1, 48}; // 304 = 0x00000130
        System.err.println("[TEST] AAD: " + Arrays.toString(aad));

        // Encrypt with seq=0
        encryptCipher.setAad(aad);
        encryptCipher.setSequenceNumber(0);
        ((Aes128Gcm) encryptCipher).resetInvocationCounter();
        byte[] encrypted = encryptCipher.encrypt(plaintext);

        System.err.println("[TEST] Encrypted length: " + encrypted.length);
        System.err.println("[TEST] Encrypted first 16: " + Arrays.toString(Arrays.copyOf(encrypted, 16)));

        // Decrypt with seq=0
        decryptCipher.setAad(aad);
        decryptCipher.setSequenceNumber(0);
        ((Aes128Gcm) decryptCipher).resetInvocationCounter();
        byte[] decrypted = decryptCipher.decrypt(encrypted);

        System.err.println("[TEST] Decrypted length: " + decrypted.length);
        System.err.println("[TEST] Decrypted first byte: " + decrypted[0]);

        assertArrayEquals(plaintext, decrypted, "Encryption/decryption round-trip failed");
        System.err.println("[TEST] SUCCESS: Round-trip test passed!");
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
