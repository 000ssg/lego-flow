package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Capture exact bytes sent and received during SSH handshake.
 */
public class SshHandshakeCaptureTest {

    @Test
    public void testCaptureHandshake() throws Exception {
        // Skip if no OpenSSH server is running on the test port
        try (Socket probe = new Socket()) {
            probe.connect(new java.net.InetSocketAddress("127.0.0.1", 2222), 2000);
        } catch (java.net.ConnectException | java.net.SocketTimeoutException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OpenSSH server not available on port 2222: " + e.getMessage());
        }

        try (Socket socket = new Socket("127.0.0.1", 2222)) {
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

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            System.out.println("Server KEXINIT length: " + serverKexInit.length);
            System.out.println("Server KEXINIT type: " + (serverKexInit[0] & 0xFF));
            System.out.println("Server KEXINIT hex: " + bytesToHex(Arrays.copyOf(serverKexInit, Math.min(100, serverKexInit.length))));

            // Build client KEXINIT
            KexInit clientKex = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKex.encode(true);
            System.out.println("Client KEXINIT length: " + clientKexBytes.length);
            System.out.println("Client KEXINIT type: " + (clientKexBytes[0] & 0xFF));
            System.out.println("Client KEXINIT hex: " + bytesToHex(Arrays.copyOf(clientKexBytes, Math.min(100, clientKexBytes.length))));

            // Send client KEXINIT
            sendPacket(out, clientKexBytes);
            System.out.println("Sent client KEXINIT");

            // Read server response
            byte[] serverResponse = readPacket(in);
            System.out.println("Server response length: " + serverResponse.length);
            System.out.println("Server response type: " + (serverResponse[0] & 0xFF));
            System.out.println("Server response hex: " + bytesToHex(Arrays.copyOf(serverResponse, Math.min(100, serverResponse.length))));

            // If server sent KEXDH_INIT (30), we're good
            if (serverResponse[0] == 30) {
                System.out.println("SUCCESS: Server sent KEXDH_INIT");
            } else {
                System.out.println("FAIL: Expected KEXDH_INIT (30), got " + serverResponse[0]);
            }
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

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        System.out.println("Read packet: packetLength=" + packetLength);
        byte[] payload = new byte[packetLength];
        readExact(in, payload);
        return payload;
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        byte[] prefix = ByteBuffer.allocate(4).putInt(payload.length).array();
        out.write(prefix);
        out.write(payload);
        out.flush();
        System.out.println("Sent packet: length=" + payload.length);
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
