package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/**
 * Systematic wire comparison test.
 * Captures exact packet format and compares algorithm lists.
 */
public class SshSystematicComparisonTest {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 2222;

    @Test
    public void testCaptureAndCompare() throws Exception {
        System.err.println("=== CAPTURE AND COMPARE ===");

        // Capture server's KEXINIT
        try (Socket s = new Socket(HOST, PORT)) {
            s.setSoTimeout(10000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            // Read banner
            byte[] banner = readLine(in);
            System.err.println("Banner: " + new String(banner, StandardCharsets.UTF_8).trim());

            // Read server KEXINIT
            byte[] serverKexinit = readPacket(in);
            if (serverKexinit == null) {
                System.err.println("ERROR: Failed to read server KEXINIT");
                return;
            }
            System.err.println("Server KEXINIT length: " + serverKexinit.length);

            // Parse server KEXINIT to get algorithm lists
            parseAndPrintAlgorithms("Server", serverKexinit);

            // Build our KEXINIT
            byte[] ourKexinit = buildMinimalKexinit(serverKexinit);
            System.err.println("Our KEXINIT length: " + ourKexinit.length);

            // Send our KEXINIT
            writePacket(out, ourKexinit);

            // Read response
            byte[] response = readPacket(in);
            if (response != null) {
                System.err.println("Server response type: " + (response[0] & 0xFF));
                System.err.println("Server response length: " + response.length);
                if (response[0] == 31) {
                    System.err.println("SUCCESS: Received KEX_ECDH_REPLY");
                } else if (response[0] == 1) {
                    System.err.println("DISCONNECT: " + new String(response, StandardCharsets.UTF_8).trim());
                } else {
                    System.err.println("Unexpected response type: " + (response[0] & 0xFF));
                }
            } else {
                System.err.println("ERROR: No response from server");
            }
        }
    }

    private void parseAndPrintAlgorithms(String label, byte[] data) {
        try {
            int offset = 4; // Skip message type

            int kexLen = ByteBuffer.wrap(data, offset, 4).getInt();
            offset += 4;
            String kex = new String(data, offset, kexLen, StandardCharsets.UTF_8);
            offset += kexLen;

            int hostkeyLen = ByteBuffer.wrap(data, offset, 4).getInt();
            offset += 4;
            String hostkey = new String(data, offset, hostkeyLen, StandardCharsets.UTF_8);
            offset += hostkeyLen;

            int cipherLen = ByteBuffer.wrap(data, offset, 4).getInt();
            offset += 4;
            String cipher = new String(data, offset, cipherLen, StandardCharsets.UTF_8);

            System.err.println(label + " algorithms:");
            System.err.println("  KEX: " + kex);
            System.err.println("  HostKey: " + hostkey);
            System.err.println("  Ciphers: " + cipher);

            // Check for strict KEX markers
            boolean hasStrictC = kex.contains("kex-strict-c-v00@openssh.com");
            boolean hasStrictS = kex.contains("kex-strict-s-v00@openssh.com");
            System.err.println("  Strict KEX: client=" + hasStrictC + " server=" + hasStrictS);
        } catch (Exception e) {
            System.err.println("Error parsing algorithms: " + e.getMessage());
        }
    }

    private byte[] buildMinimalKexinit(byte[] serverKexinit) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(512);

        // Server KEXINIT length and data
        buf.putInt(serverKexinit.length);
        buf.put(serverKexinit);

        // Our payload length (will be filled later)
        int payloadStart = buf.position();
        buf.putInt(0); // placeholder

        // Cookie
        byte[] cookie = new byte[16];
        new SecureRandom().nextBytes(cookie);
        buf.put(cookie);

        // Algorithm lists
        writeNameList(buf, "curve25519-sha256,kex-strict-c-v00@openssh.com");
        writeNameList(buf, "ssh-ed25519");
        writeNameList(buf, "aes128-gcm@openssh.com");
        writeNameList(buf, "hmac-sha2-256-etm@openssh.com");
        writeNameList(buf, "none");
        writeNameList(buf, "none");
        writeNameList(buf, "none");
        writeNameList(buf, "none");

        // Reserved
        buf.putInt(0);

        // first_kex_follows
        buf.put((byte) 0);

        int payloadEnd = buf.position();
        byte[] payload = Arrays.copyOf(buf.array(), payloadEnd);

        // Update payload length
        ByteBuffer.wrap(payload, 0, 4).putInt(payloadEnd - payloadStart);

        // Calculate padding
        int paddingLen = (8 - ((5 + payload.length - 4) % 8)) % 8;
        if (paddingLen < 4) {
            paddingLen += 8;
        }
        int packetLen = 1 + (payload.length - 4) + paddingLen;

        byte[] packet = new byte[4 + packetLen];
        ByteBuffer.wrap(packet).putInt(packetLen);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 4, packet, 5, payload.length - 4);
        new SecureRandom().nextBytes(Arrays.copyOfRange(packet, 5 + payload.length - 4, packet.length));

        return packet;
    }

    private void writeNameList(ByteBuffer buf, String names) {
        byte[] bytes = names.getBytes(StandardCharsets.UTF_8);
        buf.putInt(bytes.length);
        buf.put(bytes);
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBuf = new byte[4];
        int n = in.read(lenBuf);
        if (n < 4) return null;

        int pktLen = ByteBuffer.wrap(lenBuf).getInt();
        byte[] paddingLenBuf = new byte[1];
        in.read(paddingLenBuf);
        int paddingLen = paddingLenBuf[0] & 0xFF;
        int payloadLen = pktLen - paddingLen - 1;

        byte[] payload = new byte[payloadLen];
        int totalRead = 0;
        while (totalRead < payloadLen) {
            n = in.read(payload, totalRead, payloadLen - totalRead);
            if (n < 0) break;
            totalRead += n;
        }

        if (totalRead != payloadLen) return null;
        return payload;
    }

    private void writePacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = (8 - ((5 + payload.length) % 8)) % 8;
        if (paddingLen < 4) {
            paddingLen += 8;
        }
        int packetLen = 1 + payload.length + paddingLen;

        byte[] packet = new byte[4 + packetLen];
        ByteBuffer.wrap(packet).putInt(packetLen);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 0, packet, 5, payload.length);
        new SecureRandom().nextBytes(Arrays.copyOfRange(packet, 5 + payload.length, packet.length));

        out.write(packet);
        out.flush();
    }

    private byte[] readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            baos.write(c);
            if (c == '\n') break;
        }
        return baos.toByteArray();
    }
}
