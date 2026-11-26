package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Capture and compare wire bytes from OpenSSH server after cipher enablement.
 */
public class SshServerWireCaptureTest {

    private static final String SSHD_HOST = "127.0.0.1";
    private static final int SSHD_PORT = 2222;

    @Test
    void captureServerResponseAfterCipherEnable() throws Exception {
        try (Socket socket = new Socket(SSHD_HOST, SSHD_PORT)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server version
            String serverVersion = readLine(in);
            System.out.println("Server version: " + serverVersion);

            // Send client version
            String clientVersion = "SSH-2.0-LegoFlow-1.0\n";
            out.write(clientVersion.getBytes(StandardCharsets.UTF_8));
            out.flush();

            // Read server KEXINIT
            byte[] serverKexinit = readPacket(in);
            System.out.println("Server KEXINIT: " + serverKexinit.length + " bytes");
            System.out.println("  prefix: " + bytesToHex(Arrays.copyOf(serverKexinit, 8)));

            // Build minimal KEXDH_INIT (type 30) with uncompressed EC point
            byte[] kexdhInit = buildKexdhInit();
            System.out.println("Client KEXDH_INIT: " + kexdhInit.length + " bytes");
            System.out.println("  prefix: " + bytesToHex(Arrays.copyOf(kexdhInit, 8)));
            sendPacket(out, kexdhInit);

            // Read server KEXDH_REPLY
            byte[] kexdhReply = readPacket(in);
            System.out.println("Server KEXDH_REPLY: " + kexdhReply.length + " bytes");
            System.out.println("  prefix: " + bytesToHex(Arrays.copyOf(kexdhReply, 8)));

            // Parse KEXDH_REPLY to extract server public value and host key
            // For this test, we'll just send a dummy NEWKEYS and see what the server responds with
            byte[] newkeys = new byte[]{0x15}; // SSH_MSG_NEWKEYS
            sendPacket(out, newkeys);
            System.out.println("Client NEWKEYS sent");

            // Read server NEWKEYS
            byte[] serverNewkeys = readPacket(in);
            System.out.println("Server NEWKEYS: " + serverNewkeys.length + " bytes");
            System.out.println("  prefix: " + bytesToHex(Arrays.copyOf(serverNewkeys, 8)));

            // Now the server should send the next message with cipher enabled
            // We need to establish proper key exchange to get the cipher keys
            // For now, let's just see what the server sends
            System.out.println("\n=== Waiting for server's next packet (with cipher) ===");
            socket.setSoTimeout(5000);
            if (in.available() > 0) {
                byte[] header = new byte[4];
                readExact(in, header);
                int wirePktLen = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) |
                                  ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
                System.out.println("Server wire prefix: " + bytesToHex(header));
                System.out.println("Server wire pktLen: " + wirePktLen);
            }
        }
    }

    private byte[] buildKexdhInit() {
        // Minimal KEXDH_INIT: type=30, Q_C=65 bytes (uncompressed EC point)
        byte[] qC = new byte[65];
        qC[0] = 0x04; // Uncompressed point
        new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(qC, 1, 65));

        byte[] packet = new byte[4 + 1 + 4 + 65 + 5]; // pktLen + padLen + msgType + Q_C + padding
        java.nio.ByteBuffer.wrap(packet).putInt(packet.length - 4);
        packet[4] = 5; // padding_length
        packet[5] = 30; // SSH_MSG_KEXDH_INIT
        packet[6] = 0; packet[7] = 0; packet[8] = 0; packet[9] = 65; // Q_C length
        System.arraycopy(qC, 0, packet, 10, 65);
        for (int i = 75; i < packet.length; i++) {
            packet[i] = (byte) (i & 0xFF);
        }
        return packet;
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = 4;
        int packetLength = 4 + payload.length + paddingLen;
        byte[] packet = new byte[4 + packetLength];
        java.nio.ByteBuffer.wrap(packet).putInt(packetLength);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 0, packet, 5, payload.length);
        for (int i = 5 + payload.length; i < packet.length; i++) {
            packet[i] = (byte) (i & 0xFF);
        }
        out.write(packet);
        out.flush();
        System.out.println("Sent packet: " + packet.length + " bytes, prefix=" + bytesToHex(Arrays.copyOf(packet, 8)));
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] header = new byte[4];
        readExact(in, header);
        int packetLength = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) |
                          ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        byte[] packet = new byte[4 + packetLength];
        System.arraycopy(header, 0, packet, 0, 4);
        readExact(in, packet, 4, packetLength);
        return packet;
    }

    private void readExact(InputStream in, byte[] buf) throws IOException {
        readExact(in, buf, 0, buf.length);
    }

    private void readExact(InputStream in, byte[] buf, int offset, int length) throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int n = in.read(buf, offset + length - remaining, remaining);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            remaining -= n;
        }
    }

    private String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) ch);
        }
        return sb.toString();
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b));
        return sb.toString().trim();
    }
}