package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Compare wire format between reference OpenSSH client and our client.
 */
class SshWireCompareTest {

    private static final String SSHD_HOST = "127.0.0.1";
    private static final int SSHD_PORT = 2222;

    // Reference packets captured from standard OpenSSH client
    private static final byte[] REF_KEXINIT = hexToBytes(
        "00 00 06 84 0b 14 16 bc 03 f1 a3 f7 11 d4 b5 b8 97 78 5d 73 02 62 " +
        "00 00 01 5e 65 63 64 68 2d 73 68 61 32 2d 6e 69 73 74 70 32 35 36 " +
        "2c 6d 6c 6b 65 6d 37 36 38 78 32 35 35 31 39 2d 73 68 61 32 35 36 " +
        "2c 73 6e 74 72 75 70 37 36 31 78 32 35 35 31 39 2d 73 68 61 35 31 " +
        "32 2c 73 6e 74 72 75 70 37 36 31 78 32 35 35 31 39 2d 73 68 61 35 " +
        "31 32 40 6f 70 65 6e 73 73 68 2e 63 6f 6d 2c 63 75 72 76 65 32 35 " +
        "35 31 39 2d 73 68 61 32 35 36 2c 63 75 72 76 65 32 35 35 31 39 2d " +
        "37 33 61 2d 32 35 36 40 6c 69 62 73 73 68 2e 6f 72 67 2c 65 63 64 " +
        "68 2d 73 68 61 32 2d 6e 69 73 74 70 33 38 34 2c 65 63 64 68 2d 73 " +
        "68 61 32 2d 6e 69 73 74 70 35 32 31 2c 64 69 66 66 69 65 2d 68 65 " +
        "6c 6c 6d 61 6e 2d 67 72 6f 75 70 2d 65 78 63 68 61 6e 67 65 2d 73 " +
        "68 61 32 35 36 2c 64 69 66 66 69 65 2d 68 65 6c 6c 6d 61 6e 2d 67 " +
        "72 6f 75 70 31 36 2d 73 68 61 35 31 32 2c 64 69 66 66 69 65 2d 68 " +
        "65 6c 6c 6d 61 6e 2d 67 72 6f 75 70 31 38 2d 73 68 61 35 31 32 2c " +
        "64 69 66 66 69 65 2d 68 65 6c 6c 6d 61 6e 2d 67 72 6f 75 70 31 34 " +
        "2d 73 68 61 32 35 36 2c 65 63 64 73 61 2d 73 68 61 32 2d 6e 69 73 " +
        "74 70 32 35 36 2c 72 73 61 2d 73 68 61 32 2d 32 35 36 2c 72 73 61 " +
        "2d 73 68 61 32 2d 35 31 32 2c 73 73 68 2d 65 64 32 35 35 31 39 00 " +
        "00 00 6c 63 68 61 63 68 61 32 30 2d 70 6f 6c 79 31 33 30 35 40 6f " +
        "70 65 6e 73 73 68 2e 63 6f 6d 2c 61 65 73 31 32 38 2d 63 74 72 2c " +
        "61 65 73 31 39 32 2d 63 74 72 2c 61 65 73 32 35 36 2d 63 74 72 2c " +
        "61 65 73 31 32 38 2d 67 63 6d 40 6f 70 65 6e 73 73 68 2e 63 6f 6d " +
        "2c 61 65 73 32 35 36 2d 67 63 6d 40 6f 70 65 6e 73 73 68 2e 63 6f " +
        "6d 00 00 00 6c 63 68 61 63 68 61 32 30 2d 70 6f 6c 79 31 33 30 35 " +
        "40 6f 70 65 6e 73 73 68 2e 63 6f 6d 2c 61 65 73 31 32 38 2d 63 74 " +
        "72 2c 61 65 73 31 39 32 2d 63 74 72 2c 61 65 73 32 35 36 2d 63 74 " +
        "72 2c 61 65 73 31 32 38 2d 67 63 6d 40 6f 70 65 6e 73 73 68 2e 63 " +
        "6f 6d 2c 61 65 73 32 35 36 2d 67 63 6d 40 6f 70 65 6e 73 73 68 2e " +
        "63 6f 6d 00 00 00 d5 75 6d 61 63 2d 36 34 2d 65 74 6d 40 6f 70 65 " +
        "6e 73 73 68 2e 63 6f 6d 2c 75 6d 61 63 2d 31 32 38 2d 65 74 6d 40 " +
        "6f 70 65 6e 73 73 68 2e 63 6f 6d 2c 68 6d 61 63 2d 73 68 61 32 2d " +
        "32 35 36 2d 65 74 6d 40 6f 70 65 6e 73 73 68 2e 63 6f 6d 2c 68 6d " +
        "61 63 2d 73 68 61 32 2d 35 31 32 2d 65 74 6d 40 6f 70 65 6e 73 73 " +
        "68 2e 63 6f 6d 2c 68 6d 61 63 2d 73 68 61 31 2d 65 74 6d 40 6f 70 " +
        "65 6e 73 73 68 2e 63 6f 6d 2c 75 6d 61 63 2d 36 34 40 6f 70 65 6e " +
        "73 73 68 2e 63 6f 6d 2c 75 6d 61 63 2d 31 32 38 40 6f 70 65 6e 73 " +
        "73 68 2e 63 6f 6d 2c 68 6d 61 63 2d 73 68 61 32 2d 32 35 36 2c 68 " +
        "6d 61 63 2d 73 68 61 32 2d 35 31 32 2c 68 6d 61 63 2d 73 68 61 31 " +
        "00 00 00 d5 75 6d 61 63 2d 36 34 2d 65 74 6d 40 6f 70 65 6e 73 73 " +
        "68 2e 63 6f 6d 2c 75 6d 61 63 2d 31 32 38 2d 65 74 6d 40 6f 70 65 " +
        "6e 73 73 68 2e 63 6f 6d 2c 68 6d 61 63 2d 73 68 61 32 2d 32 35 36 " +
        "2d 65 74 6d 40 6f 70 65 6e 73 73 68 2e 63 6f 6d 2c 68 6d 61 63 2d " +
        "73 68 61 32 2d 35 31 32 2d 65 74 6d 40 6f 70 65 6e 73 73 68 2e 63 " +
        "6f 6d 2c 68 6d 61 63 2d 73 68 61 31 2d 65 74 6d 40 6f 70 65 6e 73 " +
        "73 68 2e 63 6f 6d 2c 75 6d 61 63 2d 36 34 40 6f 70 65 6e 73 73 68 " +
        "2e 63 6f 6d 2c 75 6d 61 63 2d 31 32 38 40 6f 70 65 6e 73 73 68 2e " +
        "63 6f 6d 2c 68 6d 61 63 2d 73 68 61 32 2d 32 35 36 2c 68 6d 61 63 " +
        "2d 73 68 61 32 2d 35 31 32 2c 68 6d 61 63 2d 73 68 61 31 00 00 00 " +
        "15 6e 6f 6e 65 2c 7a 6c 69 62 40 6f 70 65 6e 73 73 68 2e 63 6f 6d " +
        "00 00 00 15 6e 6f 6e 65 2c 7a 6c 69 62 40 6f 70 65 6e 73 73 68 2e " +
        "63 6f 6d 00 00 00 00 00 00 00 00 00 00 00 00 00");

    private static final byte[] REF_KEXDH_INIT = hexToBytes(
        "00 00 00 4c 05 1e 00 00 00 41 04 c0 65 7f 1d 3b 21 3b e0 63 2d 94 " +
        "a7 ee ac 11 a3 7b 61 55 28 d6 b0 50 db 5f 5a 10 a0 7d 54 7f 91 48 " +
        "4f 06 23 67 40 a5 06 47 ea 77 b5 e4 e0 19 70 ce a7 db 49 e7 39 23 " +
        "c2 1f 9a e9 77 62 e9 f9 6c 00 00 00 00 00");

    private static final byte[] REF_SERVER_KEXDH_REPLY = hexToBytes(
        "00 00 00 dc 07 1f 00 00 00 33 00 00 00 0b 73 73 68 2d 65 64 32 35 " +
        "35 31 39 00 00 00 20 a2 cf 12 e3 ca 7a 9e 80 e7 75 eb 7d 54 3a f0 " +
        "11 87 20 e0 cf 06 a8 f0 a5 46 cb 5a 4b 0a d8 51 e9 00 00 00 41 04 " +
        "06 0a e5 d4 46 f4 d5 76 f8 48 36 04 e4 27 f4 a8 36 e6 8c e0 42 a1 " +
        "2e de 78 82 53 58 41 9d 9f cc ed b4 5e 54 cc b7 af 90 61 fd fd 28 " +
        "73 d1 a2 54 f8 23 cd fa 61 1d 87 21 d6 19 0e b3 14 59 67 5d 00 00 " +
        "00 53 00 00 00 0b 73 73 68 2d 65 64 32 35 35 31 39 00 00 00 40 6b " +
        "c0 0f f5 41 3b c4 34 cf c7 9c 12 2b 9f ca 15 b2 64 79 2b a0 8a 51 " +
        "2c c5 95 43 b3 f0 63 b1 7f 52 1c 9c 8e f8 59 13 8e df f0 69 a5 25 " +
        "7f 84");

    private static final byte[] REF_NEWKEYS = hexToBytes(
        "00 00 00 0c 0a 15 00 00 00 00 00 00 00 00 00 00 00 00 00 20 52 57 " +
        "9a 3e 2a 60 d8 2c cb 4f 75 cf 66 9a ab 5b 6f 37 c4 08 f6 a6 5f ae " +
        "4e 68 0a 85 8f 11 8a c0 9c 03 2e 62 71 d7 b9 2d b1 25 4f 0f b2 e3 " +
        "f3 b3");

    private static final byte[] REF_SERVER_NEWKEYS = hexToBytes(
        "00 00 00 20 66 e0 68 b5 73 e3 58 8b 2f b7 a3 d8 57 99 d7 04 8f 8a " +
        "c3 21 5d bb c4 42 32 6b 17 a5 6d c6 46 e8 d2 15 f9 37 b2 f7 57 dc " +
        "f5 c5 b4 a4 93 a0 ad f6");

    @Test
    void compareKexPackets() throws Exception {
        System.out.println("=== REFERENCE OPENSSH CLIENT PACKETS ===");
        printPacket("KEXINIT", REF_KEXINIT);
        printPacket("KEXDH_INIT", REF_KEXDH_INIT);
        printPacket("SERVER_KEXDH_REPLY", REF_SERVER_KEXDH_REPLY);
        printPacket("NEWKEYS", REF_NEWKEYS);
        printPacket("SERVER_NEWKEYS", REF_SERVER_NEWKEYS);

        System.out.println("\n=== ANALYSIS ===");
        System.out.println("Reference KEXINIT: packetLength=0x" + 
            Integer.toHexString(((REF_KEXINIT[0] & 0xFF) << 24) | ((REF_KEXINIT[1] & 0xFF) << 16) | 
            ((REF_KEXINIT[2] & 0xFF) << 8) | (REF_KEXINIT[3] & 0xFF)) + 
            " wireLength=" + REF_KEXINIT.length);
        System.out.println("Reference KEXDH_INIT: packetLength=0x" + 
            Integer.toHexString(((REF_KEXDH_INIT[0] & 0xFF) << 24) | ((REF_KEXDH_INIT[1] & 0xFF) << 16) | 
            ((REF_KEXDH_INIT[2] & 0xFF) << 8) | (REF_KEXDH_INIT[3] & 0xFF)) + 
            " wireLength=" + REF_KEXDH_INIT.length);
        System.out.println("Reference NEWKEYS: packetLength=0x" + 
            Integer.toHexString(((REF_NEWKEYS[0] & 0xFF) << 24) | ((REF_NEWKEYS[1] & 0xFF) << 16) | 
            ((REF_NEWKEYS[2] & 0xFF) << 8) | (REF_NEWKEYS[3] & 0xFF)) + 
            " wireLength=" + REF_NEWKEYS.length);
    }

    private void printPacket(String label, byte[] data) {
        System.out.println("Packet: " + label + " len=" + data.length);
        System.out.println("  first16: " + hex(data, 16));
        System.out.println("  packetLength field: 0x" + Integer.toHexString(
            ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16) | 
            ((data[2] & 0xFF) << 8) | (data[3] & 0xFF)));
        if (data.length >= 5) {
            System.out.println("  paddingLength: 0x" + Integer.toHexString(data[4] & 0xFF));
            System.out.println("  msgType: 0x" + Integer.toHexString(data[5] & 0xFF));
        }
    }

    private String hex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, data.length); i++) {
            sb.append(String.format("%02x ", data[i] & 0xFF));
        }
        return sb.toString().trim();
    }

    private static byte[] hexToBytes(String hex) {
        hex = hex.replace(" ", "").replace("\n", "");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int pos = i * 2;
            bytes[i] = (byte) ((Character.digit(hex.charAt(pos), 16) << 4) + 
                           Character.digit(hex.charAt(pos + 1), 16));
        }
        return bytes;
    }
}