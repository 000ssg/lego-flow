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
 * Compare KEXDH_INIT bytes between OpenSSH and our implementation.
 */
public class SshKexdhInitComparisonTest {

    @Test
    public void testCompareKexdhInit() throws Exception {
        // Connect to OpenSSH server
        Socket socket = new Socket("127.0.0.1", 2222);
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();

        // Read server version
        String serverVersion = readLine(in);
        System.out.println("Server version: " + serverVersion);

        // Send client version
        out.write(("SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.16\r\n").getBytes("UTF-8"));
        out.flush();

        // Read server KEXINIT
        byte[] serverKexInit = readPacket(in);
        System.out.println("Server KEXINIT length: " + serverKexInit.length);

        // Parse server KEXINIT
        if (serverKexInit[0] == 20) {
            System.out.println("Server KEXINIT type: 20 (KEXINIT)");
        } else {
            System.out.println("Server KEXINIT type: " + (serverKexInit[0] & 0xFF));
        }

        // Build our KEXDH_INIT
        KexAlgorithm kexAlgo = new Curve25519Sha256();
        kexAlgo.init();
        byte[] e = kexAlgo.localPublicValue();
        System.out.println("Our EC point length: " + e.length);

        // Build KEXDH_INIT message with reserved field (per RFC 5656)
        // Format: [MSG][Q_C_len][Q_C][reserved_len][reserved]
        ByteBuffer buf = ByteBuffer.allocate(128);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        SshTransportCodec.writeBinary(buf, e);
        SshTransportCodec.writeBinary(buf, new byte[0]); // reserved field (empty)
        byte[] ourKexdhInit = new byte[buf.position()];
        buf.flip();
        buf.get(ourKexdhInit);

        System.out.println("Our KEXDH_INIT length: " + ourKexdhInit.length);
        System.out.println("Our KEXDH_INIT hex: " + bytesToHex(ourKexdhInit));

        // Send our KEXDH_INIT
        sendPacket(out, ourKexdhInit);
        System.out.println("Sent KEXDH_INIT");

        // Wait for server response
        Thread.sleep(1000);
        if (in.available() > 0) {
            byte[] response = readPacket(in);
            System.out.println("Server response length: " + response.length);
            System.out.println("Server response type: " + (response[0] & 0xFF));
            System.out.println("Server response hex: " + bytesToHex(response));
        } else {
            System.out.println("No server response (connection closed)");
        }

        socket.close();
    }

    private String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) ch);
        }
        return sb.toString();
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        // Read padding_length byte
        byte[] paddingLenBytes = new byte[1];
        readExact(in, paddingLenBytes);
        int paddingLength = paddingLenBytes[0] & 0xFF;
        // Read remaining payload
        int remainingLength = packetLength - 1;
        byte[] remainingPayload = new byte[remainingLength];
        readExact(in, remainingPayload);
        // Skip padding
        int payloadLength = remainingLength - paddingLength;
        byte[] message = Arrays.copyOfRange(remainingPayload, 0, payloadLength);
        return message;
    }

    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        byte[] pktLen = ByteBuffer.allocate(4).putInt(payload.length).array();
        out.write(pktLen);
        out.write(payload);
        out.flush();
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
