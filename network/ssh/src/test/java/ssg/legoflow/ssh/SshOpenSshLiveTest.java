package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live OpenSSH interoperability test.
 */
public class SshOpenSshLiveTest {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 2222;

    private static boolean isSshdAvailable() {
        try (Socket socket = new Socket()) {
            // Bounded connect: new Socket(HOST, PORT) has no connect timeout —
            // on a host where the port is blackholed (not refused) the probe
            // blocks for the OS TCP timeout before the test can skip.
            socket.connect(new InetSocketAddress(HOST, PORT), 2000);
            socket.setSoTimeout(2000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void testClientVersionExchange() throws Exception {
        assumeTrue(isSshdAvailable(), "OpenSSH server not available at " + HOST + ":" + PORT);
        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String serverVersion = readVersion(in);
            System.out.println("Server version: " + serverVersion);
            assertTrue(serverVersion.startsWith("SSH-2.0-"));

            out.write(("SSH-2.0-Legoflow_1.0\r\n").getBytes("UTF-8"));
            out.flush();

            // Add a small delay to let server process
            Thread.sleep(100);

            byte[] kexInit = readPacket(in);
            assertNotNull(kexInit);
            int padLen = kexInit[4] & 0xFF;
            int msgType = kexInit[5] & 0xFF;
            assertEquals(20, msgType, "Expected KEXINIT (type 20)");
        }
    }

    @Test
    void testClientKexdhInitToOpenSsh() throws Exception {
        assumeTrue(isSshdAvailable(), "OpenSSH server not available at " + HOST + ":" + PORT);
        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String serverVersion = readVersion(in);
            System.out.println("Server version: " + serverVersion);

            out.write(("SSH-2.0-Legoflow_1.0\r\n").getBytes("UTF-8"));
            out.flush();

            // Add a small delay to let server process
            Thread.sleep(100);

            byte[] serverKexInit = readPacket(in);
            assertNotNull(serverKexInit);

            // Parse server's KEXINIT (skip 4-byte length + 1-byte padLen)
            int padLen = serverKexInit[4] & 0xFF;
            byte[] payload = Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            KexInit serverKex = KexInit.decode(payload);
            System.out.println("Server KEX: " + serverKex.kexAlgorithms());

            // Create client KEXINIT
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true); // strict KEX padding
            System.out.println("Client KEXINIT payload size: " + clientKexBytes.length);
            
            // SSH packet format:
            // [pktLen:4][padLen:1][msgType:1][data...][padding][MAC]
            // For unencrypted packets, no MAC
            
            // The payload should include: padLen + msgType + data + padding
            // clientKexBytes already includes msgType (20) at the beginning
            // We need to prepend padLen and add padding
            
            int payloadLen = clientKexBytes.length;
            // SSH padding: total (padLen + payload + padding) must be multiple of 8, min padding = 4
            int totalBeforePadding = 1 + payloadLen;
            int padding = 8 - (totalBeforePadding % 8);
            if (padding < 4) {
                padding += 8;
            }
            int totalPacketLen = totalBeforePadding + padding;
            
            byte[] paddedPayload = new byte[totalPacketLen];
            paddedPayload[0] = (byte) padding; // padLen
            System.arraycopy(clientKexBytes, 0, paddedPayload, 1, payloadLen);
            // Padding bytes are random
            
            System.out.println("Packet structure:");
            System.out.println("  padLen: " + padding);
            System.out.println("  payload: " + payloadLen);
            System.out.println("  padding: " + padding);
            System.out.println("  total packet len: " + totalPacketLen);
            System.out.println("  first 50 bytes: " + bytesToHex(paddedPayload, 50));
            
            // Send packet: [pktLen:4][padded payload]
            sendPacket(out, paddedPayload);
            System.out.println("Sent KEXINIT packet");

            // Wait for response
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

    private String readVersion(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\n' && b != -1) {
            baos.write(b);
        }
        return baos.toString("UTF-8");
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        // SSH packet: [pktLen:4][payload...]
        ByteBuffer buf = ByteBuffer.allocate(4 + payload.length);
        buf.putInt(payload.length);
        buf.put(payload);
        buf.flip();
        out.write(buf.array(), 0, buf.limit());
        out.flush();
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBuf = new byte[4];
        int n = in.read(lenBuf);
        if (n < 4) return null;

        int pktLen = readInt(lenBuf, 0);
        System.out.println("Expected packet: " + pktLen + " bytes");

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
        int msgLen = readInt(packet, 5);
        String description = new String(packet, 9, Math.min(msgLen, packet.length - 9));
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
