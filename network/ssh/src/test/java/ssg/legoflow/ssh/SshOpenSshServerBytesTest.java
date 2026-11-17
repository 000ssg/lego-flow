package ssg.legoflow.ssh;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Debug test to capture exact bytes from OpenSSH server.
 */
public class SshOpenSshServerBytesTest {

    private static final int SERVER_PORT = 2222;
    private static final int CONNECT_TIMEOUT = 2000;

    @Test
    public void testCaptureServerBytes() throws Exception {
        // Skip if no OpenSSH server is running on the test port
        try (Socket probe = new Socket()) {
            probe.connect(new java.net.InetSocketAddress("127.0.0.1", SERVER_PORT), CONNECT_TIMEOUT);
        } catch (ConnectException | SocketTimeoutException e) {
            Assumptions.assumeTrue(false, "OpenSSH server not available on port " + SERVER_PORT + ": " + e.getMessage());
        }

        try (Socket socket = new Socket("127.0.0.1", SERVER_PORT)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server version
            String serverVersion = readBanner(in);
            System.out.println("Server version: " + serverVersion);

            // Send client version
            String clientVersion = "SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.16\n";
            out.write(clientVersion.getBytes("UTF-8"));
            out.flush();

            // Read server KEXINIT raw bytes
            // SSH wire format: [packet_length:4][padding_length:1][payload][padding]
            byte[] prefix = new byte[4];
            readExact(in, prefix);
            int packetLength = ByteBuffer.wrap(prefix).getInt();
            System.out.println("Server packet length: " + packetLength);

            // Read entire packet including padding_length byte
            byte[] packet = new byte[packetLength];
            readExact(in, packet);
            System.out.println("Server KEXINIT raw bytes:");
            System.out.println(bytesToHex(packet));
            System.out.println("Server KEXINIT first 20 bytes: " + Arrays.toString(Arrays.copyOf(packet, 20)));

            // Skip padding_length byte (first byte of packet body)
            int paddingLength = packet[0] & 0xFF;
            int payloadLength = packetLength - 1 - paddingLength;
            byte[] payload = Arrays.copyOfRange(packet, 1, 1 + payloadLength);
            System.out.println("Server KEXINIT payload length: " + payloadLength + " padding: " + paddingLength);
            System.out.println("Server KEXINIT message type: " + (payload[0] & 0xFF));

            // Parse as KEXINIT (message type 20)
            KexInit serverKex = KexInit.decode(payload);
            System.out.println("Server KEX: " + serverKex.kexAlgorithms());
            System.out.println("Server hostkey: " + serverKex.serverHostKeyAlgorithms());
            System.out.println("Server c2s cipher: " + serverKex.encryptionAlgorithmsClientToServer());
            System.out.println("Server first_kex_follows: " + serverKex.firstKexPacketFollows());
        }
    }

    private String readBanner(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n' && c != -1) {
            sb.append((char) c);
        }
        return sb.toString();
    }

    private void readExact(InputStream in, byte[] buf) throws IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += n;
        }
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b & 0xFF));
        return sb.toString().trim();
    }
}
