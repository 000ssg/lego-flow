package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Capture wire bytes from standard OpenSSH client after cipher enablement
 * to compare with what our client receives.
 */
class SshOpenSshWireCaptureTest {

    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;

    @Test
    void captureOpenSshClientPackets() throws Exception {
        List<byte[]> captures = new ArrayList<>();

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

            // Read KEXINIT
            byte[] kexinit = readPacket(in);
            captures.add(kexinit);
            System.out.println("KEXINIT: " + kexinit.length + " bytes, prefix=" + hex(kexinit, 4));

            // Send minimal KEXDH_INIT (type 30) with uncompressed EC point
            byte[] kexdhInit = buildKexdhInit();
            sendPacket(out, kexdhInit);
            System.out.println("Sent KEXDH_INIT: " + kexdhInit.length + " bytes");

            // Read KEXDH_REPLY
            byte[] kexdhReply = readPacket(in);
            captures.add(kexdhReply);
            System.out.println("KEXDH_REPLY: " + kexdhReply.length + " bytes, prefix=" + hex(kexdhReply, 4));

            // Read NEWKEYS (server sends first with no cipher)
            byte[] newkeys = readPacket(in);
            captures.add(newkeys);
            System.out.println("NEWKEYS: " + newkeys.length + " bytes, prefix=" + hex(newkeys, 4));

            // Send NEWKEYS (with no cipher)
            sendPacket(out, new byte[]{21}); // SSH_MSG_NEWKEYS
            System.out.println("Sent NEWKEYS");

            // Now read the next packet (should be encrypted with AES-GCM)
            // This is where the tag mismatch occurs
            System.out.println("Reading next packet (should be encrypted)...");
            byte[] header = new byte[4];
            readExact(in, header);
            int packetLength = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) |
                              ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
            System.out.println("Received wire prefix: " + hex(header, 4) + " = " + packetLength);

            byte[] wireData = new byte[4 + packetLength];
            System.arraycopy(header, 0, wireData, 0, 4);
            readExact(in, wireData, 4, packetLength);
            captures.add(wireData);
            System.out.println("Received encrypted packet: " + wireData.length + " bytes total");
            System.out.println("  prefix: " + hex(wireData, 4));
            System.out.println("  encrypted data: " + (wireData.length - 4) + " bytes");
        }

        // Save captures to file for analysis
        try (PrintWriter pw = new PrintWriter(new FileWriter("/tmp/ssh_capture.txt"))) {
            for (int i = 0; i < captures.size(); i++) {
                pw.println("=== Capture " + i + " ===");
                pw.println("Length: " + captures.get(i).length);
                pw.println("Hex: " + hex(captures.get(i), Math.min(100, captures.get(i).length)));
                if (captures.get(i).length >= 4) {
                    int pktLen = ((captures.get(i)[0] & 0xFF) << 24) | ((captures.get(i)[1] & 0xFF) << 16) |
                                ((captures.get(i)[2] & 0xFF) << 8) | (captures.get(i)[3] & 0xFF);
                    pw.println("packetLength field: " + pktLen);
                    if (captures.get(i).length > 4) {
                        pw.println("paddingLength: " + (captures.get(i)[4] & 0xFF));
                        pw.println("msgType: " + (captures.get(i)[5] & 0xFF));
                    }
                }
                pw.println();
            }
        }
        System.out.println("Captures saved to /tmp/ssh_capture.txt");
    }

    private byte[] buildKexdhInit() {
        // Minimal KEXDH_INIT with uncompressed EC point (65 bytes)
        byte[] qC = new byte[65];
        qC[0] = 0x04; // uncompressed point
        new Random().nextBytes(Arrays.copyOfRange(qC, 1, 65));

        ByteBuffer buf = ByteBuffer.allocate(1 + 4 + 65);
        buf.put((byte) 30); // SSH_MSG_KEXDH_INIT
        buf.putInt(65); // length of qC
        buf.put(qC);
        return buf.array();
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = 4;
        int packetLength = 1 + payload.length + paddingLen;
        byte[] packet = new byte[4 + packetLength];

        packet[0] = (byte) ((packetLength >> 24) & 0xFF);
        packet[1] = (byte) ((packetLength >> 16) & 0xFF);
        packet[2] = (byte) ((packetLength >> 8) & 0xFF);
        packet[3] = (byte) (packetLength & 0xFF);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 0, packet, 5, payload.length);
        for (int i = 5 + payload.length; i < packet.length; i++) {
            packet[i] = (byte) (i & 0xFF);
        }

        out.write(packet);
        out.flush();
        System.out.println("Sent packet: " + packet.length + " bytes, prefix=" + hex(packet, 4));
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

    private String hex(byte[] data, int maxBytes) {
        StringBuilder sb = new StringBuilder();
        int len = Math.min(data.length, maxBytes);
        for (int i = 0; i < len; i++) {
            sb.append(String.format("%02x ", data[i]));
        }
        return sb.toString().trim();
    }
}
