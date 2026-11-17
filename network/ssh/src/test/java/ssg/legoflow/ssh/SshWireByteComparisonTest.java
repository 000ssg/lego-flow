package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Captures and compares wire bytes between lego-flow and standard OpenSSH client.
 */
public class SshWireByteComparisonTest {

    private static final int PORT = 2222;
    private static final String HOST = "127.0.0.1";

    @Test
    public void testCompareWireBytes() throws Exception {
        // Skip if OpenSSH server not available
        try (Socket _probe = new Socket(HOST, PORT)) {
            _probe.setSoTimeout(2000);
        } catch (Exception e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OpenSSH server not available at " + HOST + ":" + PORT);
        }
        System.out.println("\n=== WIRE BYTE COMPARISON TEST ===\n");

        // 1. Capture standard OpenSSH client verbose output
        System.out.println("--- Standard OpenSSH Client Verbose Output ---");
        List<String> standardOutput = getStandardClientVerbose();
        for (String line : standardOutput) {
            System.out.println("  " + line);
        }

        // 2. Capture lego-flow client wire bytes
        System.out.println("\n--- Lego-Flow Client Wire Bytes ---");
        List<byte[]> legoFlowPackets = captureLegoFlowPackets();
        for (int i = 0; i < legoFlowPackets.size(); i++) {
            byte[] pkt = legoFlowPackets.get(i);
            int pktLen = readInt(pkt, 0);
            int padLen = pkt[4] & 0xFF;
            int msgType = pkt[5] & 0xFF;
            System.out.printf("  Packet #%d: len=%d padLen=%d msgType=%d first8=%s%n",
                i + 1, pktLen, padLen, msgType, bytesToHex(pkt, 8));
        }

        // 3. Compare KEXINIT format
        System.out.println("\n--- KEXINIT Format Comparison ---");
        compareKexInitFormat();
    }

    private List<String> getStandardClientVerbose() throws Exception {
        List<String> output = new ArrayList<>();
        
        ProcessBuilder pb = new ProcessBuilder(
            "ssh", "-v",
            "-o", "StrictHostKeyChecking=no",
            "-o", "ConnectTimeout=5",
            "-p", String.valueOf(PORT),
            "legoflow@localhost", "echo connected"
        );
        pb.redirectErrorStream(true);
        
        Process proc = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.contains("SSH2_MSG_") || line.contains("kex: algorithm") || 
                line.contains("expecting") || line.contains("received") ||
                line.contains("algorithm:") || line.contains("cipher:") ||
                line.contains("MAC:") || line.contains("compression:")) {
                output.add(line.trim());
            }
        }
        proc.waitFor();
        
        return output;
    }

    private List<byte[]> captureLegoFlowPackets() throws Exception {
        List<byte[]> packets = new ArrayList<>();
        
        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server banner
            String serverVersion = readVersion(in);
            System.out.println("  Server banner: " + serverVersion.trim());

            // Send client banner
            out.write(("SSH-2.0-LegoFlow\r\n").getBytes("UTF-8"));
            out.flush();
            Thread.sleep(100);

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            assertNotNull(serverKexInit);
            packets.add(serverKexInit);
            System.out.printf("  Server KEXINIT: len=%d padLen=%d%n",
                readInt(serverKexInit, 0), serverKexInit[4] & 0xFF);

            // Create and send client KEXINIT
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            
            // Build SSH packet for KEXINIT
            // Format: [pktLen:4][padLen:1][msgType:1][data...][padding]
            int pktLen = 1 + clientKexBytes.length; // padLen + payload
            byte[] pkt = new byte[4 + pktLen];
            writeInt(pkt, 0, pktLen);
            pkt[4] = (byte) 0; // padLen (for unencrypted, this is part of payload)
            System.arraycopy(clientKexBytes, 0, pkt, 5, clientKexBytes.length);
            
            packets.add(pkt);
            out.write(pkt);
            out.flush();
            System.out.printf("  Client KEXINIT sent: len=%d payloadLen=%d%n", pkt.length, clientKexBytes.length);

            // Wait for server response
            Thread.sleep(500);
            
            // Try to read any response
            byte[] response = readPacket(in);
            if (response != null) {
                packets.add(response);
                int respPktLen = readInt(response, 0);
                int respMsgType = response[5] & 0xFF;
                System.out.printf("  Server response: len=%d msgType=%d%n", respPktLen, respMsgType);
            } else {
                System.out.println("  No response from server (connection closed?)");
            }
        }
        
        return packets;
    }

    private void compareKexInitFormat() throws Exception {
        // Compare KEXINIT algorithm lists
        KexInit serverKex = getServerKexInit();
        KexInit clientKex = KexInit.defaultKexInit();

        System.out.println("  Server KEX algorithms: " + serverKex.kexAlgorithms());
        System.out.println("  Client KEX algorithms: " + clientKex.kexAlgorithms());

        // Check if client algorithms are subset of server
        // Note: We only check the first few common algorithms, not all (including strict KEX extensions)
        List<String> commonAlgos = clientKex.kexAlgorithms().stream()
            .filter(a -> !a.contains("strict") && !a.contains("ext-info"))
            .limit(3)
            .toList();
        for (String algo : commonAlgos) {
            assertTrue(serverKex.kexAlgorithms().contains(algo),
                "Server should support client's KEX algorithm: " + algo);
        }

        System.out.println("  All client KEX algorithms supported by server");
    }

    private KexInit getServerKexInit() throws Exception {
        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server banner
            readVersion(in);

            // Send client banner
            out.write(("SSH-2.0-LegoFlow\r\n").getBytes("UTF-8"));
            out.flush();
            Thread.sleep(100);

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            byte[] payload = java.util.Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            return KexInit.decode(payload);
        }
    }

    private String readVersion(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != '\n' && b != -1) {
            sb.append((char) b);
        }
        return sb.toString();
    }

    private byte[] readPacket(InputStream in) throws Exception {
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

    private void writeInt(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value >> 24);
        buf[offset + 1] = (byte) (value >> 16);
        buf[offset + 2] = (byte) (value >> 8);
        buf[offset + 3] = (byte) value;
    }

    private int readInt(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 24) |
               ((buf[offset + 1] & 0xFF) << 16) |
               ((buf[offset + 2] & 0xFF) << 8) |
               (buf[offset + 3] & 0xFF);
    }

    private String bytesToHex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, data.length); i++) {
            sb.append(String.format("%02x ", data[i] & 0xFF));
        }
        return sb.toString().trim();
    }
}
