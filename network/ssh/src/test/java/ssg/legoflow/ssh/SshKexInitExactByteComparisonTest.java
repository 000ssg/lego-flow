package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to compare exact KEXINIT bytes between OpenSSH and our implementation.
 */
public class SshKexInitExactByteComparisonTest {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 2222;

    @Test
    void testCompareKexInitBytes() throws Exception {
        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server banner
            String serverVersion = readVersion(in);
            System.out.println("Server version: " + serverVersion);

            // Send client banner (use OpenSSH version)
            out.write(("SSH-2.0-OpenSSH_10.3\r\n").getBytes("UTF-8"));
            out.flush();
            Thread.sleep(100);

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            assertNotNull(serverKexInit);

            // Extract server's KEXINIT payload (skip 4-byte length + 1-byte padLen)
            byte[] serverPayload = Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            System.out.println("Server payload length: " + serverPayload.length);
            System.out.println("Server payload hex: " + bytesToHex(serverPayload, 100));

            // Parse server KEXINIT
            KexInit serverKex = KexInit.decode(serverPayload);
            System.out.println("Server KEX: " + serverKex.kexAlgorithms());
            System.out.println("Server hostkey: " + serverKex.serverHostKeyAlgorithms());
            System.out.println("Server c2s cipher: " + serverKex.encryptionAlgorithmsClientToServer());
            System.out.println("Server s2c cipher: " + serverKex.encryptionAlgorithmsServerToClient());
            System.out.println("Server c2s mac: " + serverKex.macAlgorithmsClientToServer());
            System.out.println("Server s2c mac: " + serverKex.macAlgorithmsServerToClient());
            System.out.println("Server first_kex_follows: " + serverKex.firstKexPacketFollows());

            // Create our KEXINIT
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            System.out.println("Client payload length: " + clientKexBytes.length);
            System.out.println("Client payload hex: " + bytesToHex(clientKexBytes, 100));

            // Parse our KEXINIT
            KexInit clientKex = KexInit.decode(clientKexBytes);
            System.out.println("Client KEX: " + clientKex.kexAlgorithms());
            System.out.println("Client hostkey: " + clientKex.serverHostKeyAlgorithms());
            System.out.println("Client c2s cipher: " + clientKex.encryptionAlgorithmsClientToServer());
            System.out.println("Client s2c cipher: " + clientKex.encryptionAlgorithmsServerToClient());
            System.out.println("Client c2s mac: " + clientKex.macAlgorithmsClientToServer());
            System.out.println("Client s2c mac: " + clientKex.macAlgorithmsServerToClient());
            System.out.println("Client first_kex_follows: " + clientKex.firstKexPacketFollows());

            // Compare
            System.out.println("\n=== COMPARISON ===");
            System.out.println("Server KEX len: " + serverPayload.length);
            System.out.println("Client KEX len: " + clientKexBytes.length);
            System.out.println("Match: " + Arrays.equals(serverPayload, clientKexBytes));

            // Check each field
            System.out.println("\n=== FIELD COMPARISON ===");
            System.out.println("KEX alg match: " + serverKex.kexAlgorithms().equals(clientKex.kexAlgorithms()));
            System.out.println("Host key match: " + serverKex.serverHostKeyAlgorithms().equals(clientKex.serverHostKeyAlgorithms()));
            System.out.println("C2S cipher match: " + serverKex.encryptionAlgorithmsClientToServer().equals(clientKex.encryptionAlgorithmsClientToServer()));
            System.out.println("S2C cipher match: " + serverKex.encryptionAlgorithmsServerToClient().equals(clientKex.encryptionAlgorithmsServerToClient()));
            System.out.println("C2S mac match: " + serverKex.macAlgorithmsClientToServer().equals(clientKex.macAlgorithmsClientToServer()));
            System.out.println("S2C mac match: " + serverKex.macAlgorithmsServerToClient().equals(clientKex.macAlgorithmsServerToClient()));
            System.out.println("first_kex_follows match: " + (serverKex.firstKexPacketFollows() == clientKex.firstKexPacketFollows()));
        }
    }

    private String readVersion(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\n' && b != -1) {
            baos.write(b);
        }
        return baos.toString("UTF-8");
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBuf = new byte[4];
        int n = in.read(lenBuf);
        if (n < 4) return null;

        int pktLen = readInt(lenBuf, 0);
        byte[] packet = new byte[4 + pktLen];
        System.arraycopy(lenBuf, 0, packet, 0, 4);

        int remaining = pktLen;
        int offset = 4;
        while (remaining > 0) {
            n = in.read(packet, offset, remaining);
            if (n < 0) break;
            offset += n;
            remaining -= n;
        }

        return (offset == 4 + pktLen) ? packet : null;
    }

    private int readInt(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 24) |
               ((buf[offset + 1] & 0xFF) << 16) |
               ((buf[offset + 2] & 0xFF) << 8) |
               (buf[offset + 3] & 0xFF);
    }

    private String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, bytes.length); i++) {
            sb.append(String.format("%02x ", bytes[i] & 0xFF));
        }
        return sb.toString();
    }
}
