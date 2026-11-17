package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Test to capture and compare exact KEXINIT bytes from OpenSSH and our implementation.
 */
public class SshKexInitByteComparisonTest {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 2222;

    @Test
    void testCaptureOpenSshKexInit() throws Exception {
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
            System.out.println("Server KEXINIT length: " + serverKexInit.length);
            System.out.println("Server KEXINIT hex: " + bytesToHex(serverKexInit, 100));

            // Parse server KEXINIT
            byte[] payload = Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            KexInit serverKex = KexInit.decode(payload);
            System.out.println("Server KEX: " + serverKex.kexAlgorithms());

            // Now send our KEXINIT with OpenSSH version
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            System.out.println("Client KEXINIT length: " + clientKexBytes.length);
            System.out.println("Client KEXINIT hex: " + bytesToHex(clientKexBytes, 100));

            // Send using proper SSH packet format
            sendSshPacket(out, clientKexBytes);
            System.out.println("Sent KEXINIT");

            // Wait for response
            Thread.sleep(500);
            byte[] response = readPacket(in);
            if (response != null) {
                int msgType = response[5] & 0xFF;
                System.out.println("Received: type=" + msgType);
                if (msgType == 31) {
                    System.out.println("SUCCESS: KEXDH_REPLY");
                } else if (msgType == 1) {
                    System.out.println("DISCONNECT");
                    parseDisconnect(response);
                }
            } else {
                System.out.println("ERROR: Connection closed");
            }
        }
    }

    @Test
    void testSendOpenSshKexInit() throws Exception {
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
            System.out.println("Server KEXINIT received");

            // Extract server's KEXINIT payload (skip 4-byte length + 1-byte padLen)
            byte[] serverPayload = Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            System.out.println("Server payload length: " + serverPayload.length);

            // Send back the SAME KEXINIT (as if we were the server)
            // This should trigger the server to send KEXDH_INIT
            sendSshPacket(out, serverPayload);
            System.out.println("Sent server's KEXINIT back");

            // Wait for response
            Thread.sleep(500);
            byte[] response = readPacket(in);
            if (response != null) {
                int msgType = response[5] & 0xFF;
                System.out.println("Received: type=" + msgType);
            } else {
                System.out.println("ERROR: Connection closed");
            }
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

    private void sendSshPacket(OutputStream out, byte[] payload) throws Exception {
        int pktLen = 1 + payload.length;
        byte[] packet = new byte[pktLen];
        packet[0] = (byte) 0;
        System.arraycopy(payload, 0, packet, 1, payload.length);

        ByteBuffer buf = ByteBuffer.allocate(4 + packet.length);
        buf.putInt(packet.length);
        buf.put(packet);
        buf.flip();
        out.write(buf.array(), 0, buf.limit());
        out.flush();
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

    private void parseDisconnect(byte[] packet) {
        if (packet.length < 9) return;
        int reasonCode = readInt(packet, 5);
        int msgLen = readInt(packet, 9);
        String description = new String(packet, 13, Math.min(msgLen, packet.length - 13));
        System.out.println("Disconnect: " + reasonCode + " - " + description);
    }

    private String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, bytes.length); i++) {
            sb.append(String.format("%02x ", bytes[i] & 0xFF));
        }
        return sb.toString();
    }
}
