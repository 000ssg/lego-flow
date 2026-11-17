package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to verify the server works with a simple raw socket connection.
 */
public class SshServerConnectivityTest {

    private static final int PORT = 2222;
    private static final String HOST = "127.0.0.1";

    @Test
    public void testServerConnectivity() throws Exception {
        System.out.println("\n=== SERVER CONNECTIVITY TEST ===\n");

        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server banner
            String serverVersion = readVersion(in);
            System.out.println("[SERVER] Banner: " + serverVersion.trim());
            assertTrue(serverVersion.startsWith("SSH-2.0-"));

            // Send client banner
            out.write(("SSH-2.0-LegoFlow-Test\r\n").getBytes("UTF-8"));
            out.flush();
            Thread.sleep(200);

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            assertNotNull(serverKexInit, "Server should send KEXINIT");
            int pktLen = readInt(serverKexInit, 0);
            int padLen = serverKexInit[4] & 0xFF;
            System.out.println("[SERVER] KEXINIT: pktLen=" + pktLen + " padLen=" + padLen + " total=" + serverKexInit.length);

            // Parse server KEXINIT
            byte[] payload = java.util.Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            KexInit serverKex = KexInit.decode(payload);
            System.out.println("[SERVER] KEX algorithms: " + serverKex.kexAlgorithms());
            System.out.println("[SERVER] Host key algorithms: " + serverKex.serverHostKeyAlgorithms());

            // Create client KEXINIT
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            System.out.println("[CLIENT] KEXINIT payload: " + clientKexBytes.length + " bytes");
            System.out.println("[CLIENT] KEX algorithms: " + clientKexInit.kexAlgorithms());

            // Send client KEXINIT using proper SSH packet format
            sendSshPacket(out, clientKexBytes);
            System.out.println("[CLIENT] Sent KEXINIT packet");

            // Wait for server response
            Thread.sleep(500);

            // Try to read any response
            byte[] response = readPacket(in);
            if (response != null) {
                int respPktLen = readInt(response, 0);
                int respMsgType = response[5] & 0xFF;
                System.out.println("[SERVER] Response: pktLen=" + respPktLen + " msgType=" + respMsgType);
                
                // If we got KEXDH_INIT (type 30), server is working
                if (respMsgType == 30) {
                    System.out.println("[SUCCESS] Server sent KEXDH_INIT - connection works!");
                } else {
                    System.out.println("[INFO] Server sent message type " + respMsgType);
                }
            } else {
                System.out.println("[ERROR] No response from server - connection closed");
            }
        }
    }

    private void sendSshPacket(OutputStream out, byte[] payload) throws Exception {
        // SSH packet format: [pktLen:4][padLen:1][msgType:1][data...][padding]
        // For unencrypted packets, padLen is part of the payload
        int pktLen = 1 + payload.length; // padLen + payload
        byte[] packet = new byte[pktLen];
        packet[0] = (byte) 0; // padLen
        System.arraycopy(payload, 0, packet, 1, payload.length);

        // Send: [pktLen:4][packet]
        ByteBuffer buf = ByteBuffer.allocate(4 + packet.length);
        buf.putInt(packet.length);
        buf.put(packet);
        buf.flip();
        out.write(buf.array(), 0, buf.limit());
        out.flush();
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

    private int readInt(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 24) |
               ((buf[offset + 1] & 0xFF) << 16) |
               ((buf[offset + 2] & 0xFF) << 8) |
               (buf[offset + 3] & 0xFF);
    }
}
