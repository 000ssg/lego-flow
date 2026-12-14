package ssg.legoflow.ssh.cipher;

import org.junit.jupiter.api.Test;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test multiple AES-GCM nonce/key derivation variants to find what matches OpenSSH.
 */
public class AesGcmOpenSshVariantTest {

    // Test vector from a real OpenSSH connection
    private static final byte[] KEY_C2S = hexToBytes("ca71e5f1fe84b5495a86ef5aa4a4d8e1");
    private static final byte[] IV_C2S = hexToBytes("f91d971f10e52467f2b95310");
    private static final byte[] KEY_S2C = hexToBytes("5951597d52a92890cb923d38885c215c");
    private static final byte[] IV_S2C = hexToBytes("50c293670cc0629f038afb b4");
    private static final byte[] SESSION_ID = hexToBytes("c973d0783ef1b65f389b4859c0cb4c2f6d299ca000e9ac881529c621bee831d6");
    private static final byte[] SHARED_SECRET = hexToBytes("1707548f0e7e55e1fa199315a404c65c15774f28eee7d5aa68096ce61771223b");
    private static final byte[] EXCHANGE_HASH = hexToBytes("c973d0783ef1b65f389b4859c0cb4c2f6d299ca000e9ac881529c621bee831d6");

    @Test
    public void testVariant1_NonceIV8Seq4() throws Exception {
        // Variant 1: nonce = IV[0..7] || seq[0..3]
        byte[] nonce = new byte[12];
        System.arraycopy(IV_C2S, 0, nonce, 0, 8);
        nonce[8] = (byte) 0;
        nonce[9] = (byte) 0;
        nonce[10] = (byte) 0;
        nonce[11] = (byte) 0;
        
        System.err.println("[Variant1] nonce=" + Arrays.toString(nonce));
        
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), 
                    new GCMParameterSpec(128, nonce));
        
        byte[] aad = ByteBuffer.allocate(4).putInt(44).array();
        cipher.updateAAD(aad);
        byte[] plaintext = new byte[] {9, 30, 0, 0, 0, 41, 0, 4, 110, 105, 115, 116, 112, 50, 53, 54};
        byte[] ct = cipher.doFinal(plaintext);
        System.err.println("[Variant1] encrypted=" + bytesToHex(ct));
    }

    @Test
    public void testVariant2_NonceFullIVSeqIncremented() throws Exception {
        // Variant 2: nonce = full IV, but increment last 4 bytes for each packet
        byte[] nonce = Arrays.copyOf(IV_C2S, 12);
        // OpenSSH might increment the counter before each use
        int counter = ByteBuffer.wrap(Arrays.copyOfRange(nonce, 8, 12)).getInt();
        counter++;
        ByteBuffer.wrap(Arrays.copyOfRange(nonce, 8, 12)).putInt(counter);
        
        System.err.println("[Variant2] nonce=" + Arrays.toString(nonce));
        
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), 
                    new GCMParameterSpec(128, nonce));
        
        byte[] aad = ByteBuffer.allocate(4).putInt(44).array();
        cipher.updateAAD(aad);
        byte[] plaintext = new byte[] {9, 30, 0, 0, 0, 41, 0, 4, 110, 105, 115, 116, 112, 50, 53, 54};
        byte[] ct = cipher.doFinal(plaintext);
        System.err.println("[Variant2] encrypted=" + bytesToHex(ct));
    }

    @Test
    public void testVariant3_KeyDerivationOpenSSH() throws Exception {
        // OpenSSH key derivation: K1 = HASH(K || H || "A" || session_id)
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        
        // Derive C2S key (char 'A')
        md.reset();
        md.update(SHARED_SECRET);
        md.update(EXCHANGE_HASH);
        md.update((byte) 'A');
        md.update(SESSION_ID);
        byte[] keyC2S_derived = md.digest();
        
        System.err.println("[Variant3] keyC2S_derived=" + bytesToHex(keyC2S_derived));
        System.err.println("[Variant3] expected=" + bytesToHex(KEY_C2S));
        System.err.println("[Variant3] match=" + Arrays.equals(keyC2S_derived, KEY_C2S));
        
        // Derive C2S IV (char 'B')
        md.reset();
        md.update(SHARED_SECRET);
        md.update(EXCHANGE_HASH);
        md.update((byte) 'B');
        md.update(SESSION_ID);
        byte[] ivC2S_derived = md.digest();
        
        System.err.println("[Variant3] ivC2S_derived=" + bytesToHex(ivC2S_derived));
        System.err.println("[Variant3] expected=" + bytesToHex(IV_C2S));
        System.err.println("[Variant3] match=" + Arrays.equals(ivC2S_derived, IV_C2S));
    }

    @Test
    public void testVariant4_KeyDerivationRFC4253() throws Exception {
        // RFC 4253 key derivation: K1 = HASH(K || H || "A" || K[0..19] || count)
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        
        // Derive C2S key (char 'A')
        md.reset();
        md.update(SHARED_SECRET);
        md.update(EXCHANGE_HASH);
        md.update((byte) 'A');
        md.update(Arrays.copyOfRange(SHARED_SECRET, 0, 20));
        md.update(ByteBuffer.allocate(4).putInt(1).array());
        byte[] hash = md.digest();
        
        System.err.println("[Variant4] keyC2S_derived=" + bytesToHex(Arrays.copyOf(hash, 16)));
        System.err.println("[Variant4] expected=" + bytesToHex(KEY_C2S));
        System.err.println("[Variant4] match=" + Arrays.equals(Arrays.copyOf(hash, 16), KEY_C2S));
    }

    @Test
    public void testVariant5_EncryptDecryptRoundtrip() throws Exception {
        // Test encrypt/decrypt with different nonce variants
        byte[] plaintext = new byte[] {9, 30, 0, 0, 0, 41, 0, 4, 110, 105, 115, 116, 112, 50, 53, 54};
        byte[] aad = ByteBuffer.allocate(4).putInt(plaintext.length).array();
        
        // Variant 1
        byte[] nonce1 = new byte[12];
        System.arraycopy(IV_C2S, 0, nonce1, 0, 8);
        try {
            Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
            enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), new GCMParameterSpec(128, nonce1));
            enc.updateAAD(aad);
            byte[] ct = enc.doFinal(plaintext);
            
            Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
            dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), new GCMParameterSpec(128, nonce1));
            dec.updateAAD(aad);
            byte[] pt = dec.doFinal(ct);
            
            System.err.println("[Variant5] Variant1 roundtrip: " + Arrays.equals(pt, plaintext));
        } catch (Exception e) {
            System.err.println("[Variant5] Variant1 error: " + e.getMessage());
        }
        
        // Variant 2 (incremented counter)
        byte[] nonce2 = Arrays.copyOf(IV_C2S, 12);
        int counter = ByteBuffer.wrap(Arrays.copyOfRange(nonce2, 8, 12)).getInt();
        counter++;
        ByteBuffer.wrap(Arrays.copyOfRange(nonce2, 8, 12)).putInt(counter);
        
        try {
            Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
            enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), new GCMParameterSpec(128, nonce2));
            enc.updateAAD(aad);
            byte[] ct = enc.doFinal(plaintext);
            
            Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
            dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY_C2S, "AES"), new GCMParameterSpec(128, nonce2));
            dec.updateAAD(aad);
            byte[] pt = dec.doFinal(ct);
            
            System.err.println("[Variant5] Variant2 roundtrip: " + Arrays.equals(pt, plaintext));
        } catch (Exception e) {
            System.err.println("[Variant5] Variant2 error: " + e.getMessage());
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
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
