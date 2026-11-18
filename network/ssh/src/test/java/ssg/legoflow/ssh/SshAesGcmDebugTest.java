package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Debug test to analyze the server's encrypted packet.
 */
class SshAesGcmDebugTest {

    @Test
    void debugServerPacket() throws Exception {
        // Simulate the keys and IVs from the interop test
        byte[] keyC2S = hexToBytes("a62e385e71768b0c664e9c1afbcd13aa");
        byte[] ivC2S = hexToBytes("1ce60a5f4cb1779318c004e6");
        byte[] keyS2C = hexToBytes("5b7c358b11bdb4274600913af917acc9");
        byte[] ivS2C = hexToBytes("68871f82e76ee91ad87fe6a2");

        System.out.println("=== C2S (client to server) ===");
        System.out.println("key: " + bytesToHex(keyC2S));
        System.out.println("iv: " + bytesToHex(ivC2S));

        System.out.println("\n=== S2C (server to client) ===");
        System.out.println("key: " + bytesToHex(keyS2C));
        System.out.println("iv: " + bytesToHex(ivS2C));

        // Test encryption/decryption with actual keys
        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(keyS2C, ivS2C, false);

        // Try to decrypt a sample packet
        // The server sends wire prefix [0, 0, 1, 48] = 304
        // Let's create a dummy encrypted packet
        byte[] wireData = new byte[324];
        wireData[0] = 0;
        wireData[1] = 0;
        wireData[2] = (byte) 1;
        wireData[3] = 48;
        // Fill rest with dummy data
        Arrays.fill(wireData, 4, 324, (byte) 0);

        int packetLength = ByteBuffer.wrap(wireData, 0, 4).getInt();
        System.out.println("Server packet_length: " + packetLength);

        // Try to decrypt with AAD = packet_length
        byte[] aad = Arrays.copyOfRange(wireData, 0, 4);
        System.out.println("AAD: " + bytesToHex(aad));

        // The encrypted data starts at offset 4
        byte[] encrypted = Arrays.copyOfRange(wireData, 4, wireData.length);
        System.out.println("Encrypted length: " + encrypted.length);

        try {
            byte[] decrypted = cipher.decryptWithAad(encrypted, aad);
            System.out.println("Decrypted: " + bytesToHex(decrypted));
        } catch (Exception e) {
            System.out.println("Decryption failed: " + e.getMessage());
        }
    }

    private byte[] hexToBytes(String hex) {
        hex = hex.replace(" ", "");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}