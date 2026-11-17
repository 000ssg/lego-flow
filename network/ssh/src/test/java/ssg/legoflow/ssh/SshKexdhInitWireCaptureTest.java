package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.Curve25519Sha256;
import ssg.legoflow.ssh.kex.KexAlgorithm;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Capture exact wire bytes for KEXDH_INIT and compare with OpenSSH.
 */
public class SshKexdhInitWireCaptureTest {

    @Test
    public void testCaptureKexdhInit() throws Exception {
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

        // Read server KEXINIT (raw wire format)
        byte[] serverKexInitRaw = readRawPacket(in);
        System.out.println("Server KEXINIT raw length: " + serverKexInitRaw.length);
        System.out.println("Server KEXINIT raw hex: " + bytesToHex(serverKexInitRaw));

        // Build our KEXINIT
        KexInit clientKex = KexInit.defaultKexInit();
        byte[] clientKexInit = clientKex.encode(true); // strict KEX padding

        // Send our KEXINIT (raw wire format)
        sendRawPacket(out, clientKexInit);
        System.out.println("Sent client KEXINIT, length=" + clientKexInit.length);

        // Read server response (should be KEXDH_INIT request or similar)
        Thread.sleep(100);
        if (in.available() > 0) {
            byte[] response = readRawPacket(in);
            System.out.println("Server response raw length: " + response.length);
            System.out.println("Server response raw hex: " + bytesToHex(response));
        } else {
            System.out.println("No server response after KEXINIT");
        }

        // Now build and send KEXDH_INIT
        KexAlgorithm kexAlgo = new Curve25519Sha256();
        kexAlgo.init();
        byte[] e = kexAlgo.localPublicValue();
        System.out.println("Our EC point length: " + e.length);
        System.out.println("Our EC point hex: " + bytesToHex(e));

        // Build KEXDH_INIT message (raw)
        ByteBuffer buf = ByteBuffer.allocate(128);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        SshTransportCodec.writeBinary(buf, e);
        byte[] kexdhInit = new byte[buf.position()];
        buf.flip();
        buf.get(kexdhInit);

        System.out.println("Our KEXDH_INIT length: " + kexdhInit.length);
        System.out.println("Our KEXDH_INIT hex: " + bytesToHex(kexdhInit));

        // Send KEXDH_INIT (raw)
        sendRawPacket(out, kexdhInit);
        System.out.println("Sent KEXDH_INIT");

        // Wait for server response
        Thread.sleep(500);
        if (in.available() > 0) {
            byte[] response = readRawPacket(in);
            System.out.println("Server response after KEXDH_INIT length: " + response.length);
            System.out.println("Server response after KEXDH_INIT hex: " + bytesToHex(response));
            System.out.println("Server response type: " + (response[0] & 0xFF));
        } else {
            System.out.println("No server response after KEXDH_INIT (connection closed)");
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

    // Read raw packet including wire format (pktLen + paddingLen + payload + padding)
    private byte[] readRawPacket(InputStream in) throws IOException {
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        // Read entire packet including padding
        byte[] packet = new byte[packetLength];
        readExact(in, packet);
        return packet;
    }

    // Send raw packet (just payload, caller must include pktLen)
    private void sendRawPacket(OutputStream out, byte[] payload) throws IOException {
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
