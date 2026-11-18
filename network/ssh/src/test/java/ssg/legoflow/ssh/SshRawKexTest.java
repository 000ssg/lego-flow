package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Capture raw SSH wire bytes to debug AES-GCM decryption.
 * Compares our client's wire format with standard OpenSSH client.
 */
class SshRawKexTest {

    @Test
    void testRawKexWithOpenSsh() throws Exception {
        // Test 1: Capture what the standard OpenSSH client sends
        System.out.println("=== Test 1: Standard OpenSSH client behavior ===");
        testStandardClient();

        // Test 2: Capture what our client sends
        System.out.println("\n=== Test 2: Our client behavior ===");
        testOurClient();
    }

    private void testStandardClient() throws Exception {
        // Use tcpdump to capture SSH traffic
        System.out.println("Run: tcpdump -i lo -w /tmp/ssh_std.pcap port 2222 &");
        System.out.println("Then run: ssh -p 2222 legoflow@localhost echo test");
        System.out.println("Then: tcpdump -r /tmp/ssh_std.pcap -XX | head -100");
    }

    private void testOurClient() throws Exception {
        try (Socket socket = new Socket("localhost", 2222)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server version
            BufferedReader reader = new BufferedReader(new InputStreamReader(in));
            String serverVersion = reader.readLine();
            System.out.println("Server version: " + serverVersion);

            // Send our version
            String clientVersion = "SSH-2.0-LegoFlow-1.0\n";
            out.write(clientVersion.getBytes(StandardCharsets.UTF_8));
            out.flush();
            System.out.println("Sent version: " + clientVersion.trim());

            // Read KEXINIT
            byte[] kexinit = readPacket(in);
            System.out.println("Received KEXINIT: " + kexinit.length + " bytes");
            System.out.println("  first8: " + bytesToHex(kexinit, 8));
            System.out.println("  wire prefix: " + bytesToHex(kexinit, 4));
            System.out.println("  packet_length field: " + getInt(kexinit, 0));

            // Send KEXDH_INIT (type 30) with regular KEX padding
            byte[] kexdhInitPayload = buildKexdhInit();
            sendPacket(out, kexdhInitPayload);
            System.out.println("Sent KEXDH_INIT: " + kexdhInitPayload.length + " bytes payload");

            // Wait for NEWKEYS
            Thread.sleep(500);
            if (in.available() > 0) {
                byte[] newkeys = readPacket(in);
                System.out.println("Received NEWKEYS: " + newkeys.length + " bytes");
                System.out.println("  first8: " + bytesToHex(newkeys, 8));
                System.out.println("  wire prefix: " + bytesToHex(newkeys, 4));
                System.out.println("  packet_length field: " + getInt(newkeys, 0));

                // Parse the packet
                int packetLength = getInt(newkeys, 0);
                int paddingLength = newkeys[4] & 0xFF;
                int payloadLength = packetLength - 1 - paddingLength;
                System.out.println("  packet_length: " + packetLength);
                System.out.println("  padding_length: " + paddingLength);
                System.out.println("  payload_length: " + payloadLength);
                System.out.println("  msg_type: " + (newkeys[5] & 0xFF));
            } else {
                System.out.println("No NEWKEYS received - server may have closed connection");
            }
        }
    }

    private byte[] buildKexdhInit() {
        // Build a minimal KEXDH_INIT message
        // type=30, then ECDH public value (compressed P-256 point = 33 bytes)
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write(30); // type KEXDH_INIT

            // Compressed P-256 point (33 bytes)
            out.write(0x02); // compressed point format
            byte[] point = new byte[32];
            for (int i = 0; i < 32; i++) {
                point[i] = (byte)(i + 1);
            }
            writeMpint(out, point);

            // Pad to 76 bytes total (packet_length=76, padding_length=5)
            byte[] payload = out.toByteArray();
            int paddingLen = 76 - 4 - payload.length; // 76 = packet_length, 4 = header
            if (paddingLen < 4) {
                paddingLen += 4;
            }
            byte[] padded = new byte[payload.length + paddingLen];
            System.arraycopy(payload, 0, padded, 0, payload.length);
            for (int i = payload.length; i < padded.length; i++) {
                padded[i] = (byte)(i & 0xFF);
            }
            return padded;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private void writeMpint(ByteArrayOutputStream out, byte[] value) throws IOException {
        // Skip leading zeros
        int start = 0;
        while (start < value.length - 1 && value[start] == 0) {
            start++;
        }
        out.write((value.length - start) >> 24);
        out.write((value.length - start) >> 16);
        out.write((value.length - start) >> 8);
        out.write((value.length - start));
        out.write(value, start, value.length - start);
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = 5; // minimum padding
        int packetLength = 1 + payload.length + paddingLen;
        byte[] packet = new byte[4 + packetLength];

        // packet_length
        packet[0] = (byte)((packetLength >> 24) & 0xFF);
        packet[1] = (byte)((packetLength >> 16) & 0xFF);
        packet[2] = (byte)((packetLength >> 8) & 0xFF);
        packet[3] = (byte)(packetLength & 0xFF);

        // padding_length
        packet[4] = (byte)paddingLen;

        // payload
        System.arraycopy(payload, 0, packet, 5, payload.length);

        // padding
        for (int i = 5 + payload.length; i < packet.length; i++) {
            packet[i] = (byte)(i & 0xFF);
        }

        out.write(packet);
        out.flush();
        System.out.println("Sent packet: " + packet.length + " bytes wire, " + payload.length + " bytes payload");
        System.out.println("  wire prefix: " + bytesToHex(packet, 4));
        System.out.println("  packet_length field: " + packetLength);
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] header = new byte[4];
        readExact(in, header);

        int packetLength = ((header[0] & 0xFF) << 24) |
                          ((header[1] & 0xFF) << 16) |
                          ((header[2] & 0xFF) << 8) |
                          (header[3] & 0xFF);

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

    private int getInt(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24) |
               ((data[offset + 1] & 0xFF) << 16) |
               ((data[offset + 2] & 0xFF) << 8) |
               (data[offset + 3] & 0xFF);
    }

    private String bytesToHex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len && i < data.length; i++) {
            if (i > 0) sb.append(" ");
            sb.append(String.format("%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
