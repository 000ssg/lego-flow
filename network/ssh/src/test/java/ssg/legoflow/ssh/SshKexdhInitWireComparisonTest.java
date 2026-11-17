package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.Curve25519Sha256;
import ssg.legoflow.ssh.kex.KexAlgorithm;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Compare exact wire bytes between our implementation and OpenSSH.
 */
public class SshKexdhInitWireComparisonTest {

    @Test
    public void testCompareKexdhInitBytes() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", 2222)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server version
            String serverVersion = readLine(in);
            System.out.println("Server version: " + serverVersion);

            // Send client version
            out.write(("SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.16\r\n").getBytes());
            out.flush();

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            System.out.println("Server KEXINIT length: " + serverKexInit.length);
            System.out.println("Server KEXINIT raw hex: " + bytesToHex(Arrays.copyOf(serverKexInit, Math.min(100, serverKexInit.length))));

            // Parse server KEXINIT
            if (serverKexInit[0] == 20) {
                ssg.legoflow.ssh.kex.KexInit serverKex = ssg.legoflow.ssh.kex.KexInit.decode(serverKexInit);
                System.out.println("Server KEX: " + serverKex.kexAlgorithms());
                System.out.println("Server hostkey: " + serverKex.serverHostKeyAlgorithms());
            }

            // Build our KEXINIT
            ssg.legoflow.ssh.kex.KexInit clientKex = ssg.legoflow.ssh.kex.KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKex.encode(true);
            System.out.println("Our KEXINIT length: " + clientKexBytes.length);
            System.out.println("Our KEXINIT hex: " + bytesToHex(Arrays.copyOf(clientKexBytes, Math.min(100, clientKexBytes.length))));

            // Send our KEXINIT
            sendPacket(out, clientKexBytes);
            System.out.println("Sent client KEXINIT");

            // Generate EC keypair
            KexAlgorithm kexAlgo = new Curve25519Sha256();
            kexAlgo.init();
            byte[] e = kexAlgo.localPublicValue();
            System.out.println("Our EC point length: " + e.length);
            System.out.println("Our EC point hex: " + bytesToHex(e));

            // Build KEXDH_INIT
            ByteBuffer buf = ByteBuffer.allocate(128);
            buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
            SshTransportCodec.writeBinary(buf, e);
            byte[] kexdhInit = new byte[buf.position()];
            buf.flip();
            buf.get(kexdhInit);

            System.out.println("Our KEXDH_INIT length: " + kexdhInit.length);
            System.out.println("Our KEXDH_INIT hex: " + bytesToHex(kexdhInit));

            // Send KEXDH_INIT
            sendPacket(out, kexdhInit);
            System.out.println("Sent KEXDH_INIT");

            // Try to read response
            byte[] prefix = new byte[4];
            int n = in.read(prefix);
            if (n == 4) {
                int packetLength = ByteBuffer.wrap(prefix).getInt();
                System.out.println("Received packet length: " + packetLength);

                // Read padding_length
                byte[] padLenBytes = new byte[1];
                in.read(padLenBytes);
                int paddingLength = padLenBytes[0] & 0xFF;
                System.out.println("Padding length: " + paddingLength);

                // Read remaining
                byte[] remaining = new byte[packetLength - 1];
                in.read(remaining);

                // Extract message
                byte[] message = Arrays.copyOfRange(remaining, 0, remaining.length - paddingLength);
                System.out.println("Message type: " + (message[0] & 0xFF));
                System.out.println("Message length: " + message.length);
            } else {
                System.out.println("No server response (connection closed)");
            }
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

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLength = 16;
        int packetLength = 1 + payload.length + paddingLength;
        byte[] packet = new byte[4 + packetLength];
        ByteBuffer.wrap(packet).putInt(packetLength);
        packet[4] = (byte) paddingLength;
        System.arraycopy(payload, 0, packet, 5, payload.length);
        out.write(packet);
        out.flush();
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int packetLength = ByteBuffer.wrap(prefix).getInt();

        byte[] paddingLenBytes = new byte[1];
        readExact(in, paddingLenBytes);
        int paddingLength = paddingLenBytes[0] & 0xFF;

        int remainingLength = packetLength - 1;
        byte[] remaining = new byte[remainingLength];
        readExact(in, remaining);

        // Message starts at offset 0, length = remaining - padding
        int messageLength = remainingLength - paddingLength;
        byte[] message = Arrays.copyOfRange(remaining, 0, messageLength);
        return message;
    }

    private void readExact(InputStream in, byte[] buf) throws IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) throw new EOFException("Unexpected EOF");
            offset += n;
        }
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b & 0xFF));
        return sb.toString().trim();
    }
}
