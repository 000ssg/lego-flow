package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.passthrough.Direction;
import ssg.legoflow.service.passthrough.PassThroughConnection;
import ssg.legoflow.service.passthrough.WireCaptureInterceptor;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debug test: compare lego-flow client with reference OpenSSH client byte-by-byte.
 */
class SshOpenSshDebugTest {

    private static final String SSHD_HOST = "127.0.0.1";
    private static final int SSHD_PORT = 2222;
    private static final int PASS_THROUGH_PORT = 2223;

    @Test
    void compareWithReferenceClient() throws Exception {
        // Start pass-through to capture reference client packets
        WireCaptureInterceptor capture = new WireCaptureInterceptor();
        PassThroughConnection passThrough = new PassThroughConnection();
        passThrough.addRoute(PASS_THROUGH_PORT, new InetSocketAddress(SSHD_HOST, SSHD_PORT));
        passThrough.addInterceptor(capture);
        passThrough.start();
        Thread.sleep(500);

        System.out.println("=== CAPTURING REFERENCE OPENSSH CLIENT ===");

        // Connect reference client through pass-through
        ProcessBuilder pb = new ProcessBuilder(
            "ssh", "-v",
            "-p", String.valueOf(PASS_THROUGH_PORT),
            "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "legoflow@localhost", "echo test"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();

        // Wait for KEX to complete (or fail)
        Thread.sleep(2000);
        p.destroy();

        // Print captured packets
        System.out.println("\n=== CAPTURED PACKETS ===");
        for (int i = 0; i < capture.getEntries().size(); i++) {
            var cap = capture.getEntries().get(i);
            System.out.println("Capture[" + i + "]: dir=" + cap.direction() + " len=" + cap.data().length);
            System.out.println("  hex: " + bytesToHex(cap.data(), Math.min(100, cap.data().length)));
        }

        // Find KEXINIT and KEXDH_INIT from reference
        byte[] refKexInit = null;
        byte[] refKexdhInit = null;
        for (int i = 0; i < capture.getEntries().size(); i++) {
            var cap = capture.getEntries().get(i);
            if (cap.direction() == Direction.LOCAL_TO_REMOTE && cap.data().length > 4) {
                int pktLen = ByteBuffer.wrap(cap.data()).getInt();
                if (pktLen > 0 && pktLen < cap.data().length) {
                    byte padLen = cap.data()[4];
                    int payloadLen = pktLen - 1 - (padLen & 0xFF);
                    if (payloadLen > 0 && cap.data()[5] == 20) { // KEXINIT
                        refKexInit = java.util.Arrays.copyOfRange(cap.data(), 0, 4 + pktLen);
                    } else if (payloadLen > 0 && cap.data()[5] == 30) { // KEXDH_INIT
                        refKexdhInit = java.util.Arrays.copyOfRange(cap.data(), 0, 4 + pktLen);
                    }
                }
            }
        }

        if (refKexInit != null) {
            System.out.println("\n=== REFERENCE KEXINIT ===");
            System.out.println("Wire len: " + refKexInit.length);
            System.out.println("Hex: " + bytesToHex(refKexInit, refKexInit.length));
            ByteBuffer refBuf = ByteBuffer.wrap(refKexInit);
            int refPktLen = refBuf.getInt();
            byte refPadLen = refBuf.get();
            System.out.println("pkt_len=" + refPktLen + " pad_len=" + (refPadLen & 0xFF));
        }

        if (refKexdhInit != null) {
            System.out.println("\n=== REFERENCE KEXDH_INIT ===");
            System.out.println("Wire len: " + refKexdhInit.length);
            System.out.println("Hex: " + bytesToHex(refKexdhInit, refKexdhInit.length));
        }

        passThrough.stop();

        // Now test with our client
        System.out.println("\n=== TESTING LEGO-FLOW CLIENT ===");
        testLegoFlowClient();
    }

    private void testLegoFlowClient() throws Exception {
        Socket sock = new Socket(SSHD_HOST, SSHD_PORT);
        sock.setSoTimeout(10000);

        // Read banner
        BufferedReader bannerReader = new BufferedReader(new InputStreamReader(sock.getInputStream()));
        String banner = bannerReader.readLine();
        System.out.println("Banner: " + banner);

        // Send client version
        sock.getOutputStream().write(("SSH-2.0-legoflow_1.0\n").getBytes());
        sock.getOutputStream().flush();

        // Read server KEXINIT (full packet with 4-byte length prefix)
        byte[] serverKexInitPacket = readFullPacket(sock);
        System.out.println("\nServer KEXINIT packet len: " + serverKexInitPacket.length);
        System.out.println("Server KEXINIT packet hex: " + bytesToHex(serverKexInitPacket, Math.min(50, serverKexInitPacket.length)));

        // Parse server KEXINIT: 4-byte length | padding_len | msg_type | cookie | ...
        ByteBuffer srvBuf = ByteBuffer.wrap(serverKexInitPacket);
        int srvPktLen = srvBuf.getInt();
        byte srvPadLen = srvBuf.get();
        byte srvMsgType = srvBuf.get();
        System.out.println("Srv pkt_len=" + srvPktLen + " pad_len=" + (srvPadLen & 0xFF) + " msg_type=" + (srvMsgType & 0xFF) + " (expected 20=KEXINIT)");

        byte[] cookie = new byte[16];
        srvBuf.get(cookie);
        System.out.println("Server cookie: " + bytesToHex(cookie, 16));

        String serverKexAlgos = SshTransportCodec.readString(srvBuf);
        System.out.println("Server KEX algos: " + serverKexAlgos);

        boolean firstKexFollows = srvBuf.get() != 0;
        System.out.println("Server firstKexFollows=" + firstKexFollows);

        // Build our KEXINIT
        KexInit clientKex = KexInit.defaultKexInit();
        byte[] ourKexBytes = clientKex.encode(false);
        System.out.println("\nOur KEXINIT len: " + ourKexBytes.length);
        System.out.println("Our KEXINIT hex: " + bytesToHex(ourKexBytes, Math.min(50, ourKexBytes.length)));
        System.out.println("Our KEX algos: " + clientKex.kexAlgorithms());

        // Send our KEXINIT
        sendPacket(sock, ourKexBytes);
        System.out.println("Our KEXINIT sent");

        // Generate ECDH keypair
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = kpg.generateKeyPair();
        ECPublicKey pubKey = (ECPublicKey) keyPair.getPublic();
        ECPoint point = pubKey.getW();
        byte[] pubBytes = encodeEcPoint(point, 32);

        System.out.println("\nOur public key len: " + pubBytes.length);
        System.out.println("Our public key hex: " + bytesToHex(pubBytes, pubBytes.length));

        // Build and send KEXDH_INIT
        byte[] kexdhInit = buildKexdhInit(pubBytes);
        System.out.println("\nOur KEXDH_INIT len: " + kexdhInit.length);
        System.out.println("Our KEXDH_INIT hex: " + bytesToHex(kexdhInit, kexdhInit.length));

        sendPacket(sock, kexdhInit);
        System.out.println("Our KEXDH_INIT sent");

        // Try to read response
        System.out.println("\nWaiting for KEXDH_REPLY...");
        Thread.sleep(100);
        System.out.println("Socket available: " + sock.getInputStream().available());

        try {
            byte[] response = readPacket(sock);
            System.out.println("Response type: " + (response[0] & 0xFF));
            System.out.println("Response len: " + response.length);
            System.out.println("Response hex: " + bytesToHex(response, Math.min(100, response.length)));

            if (response[0] == 31) {
                System.out.println("SUCCESS: Received KEX_ECDH_REPLY");
            } else if (response[0] == 1) {
                ByteBuffer respBuf = ByteBuffer.wrap(response);
                respBuf.get(); // skip msg type
                int reason = respBuf.getInt();
                String desc = SshTransportCodec.readString(respBuf);
                System.out.println("DISCONNECT: reason=" + reason + " desc=" + desc);
            }
        } catch (SocketTimeoutException e) {
            System.out.println("FAIL: Timeout - server closed connection");
            sock.setSoTimeout(100);
            try {
                byte[] remaining = new byte[1024];
                int n = sock.getInputStream().read(remaining);
                if (n > 0) {
                    System.out.println("Remaining data: " + n + " bytes: " + bytesToHex(remaining, n));
                }
            } catch (IOException ex) {
                System.out.println("No remaining data");
            }
        }

        sock.close();
    }

    private byte[] readPacket(Socket sock) throws IOException {
        InputStream in = sock.getInputStream();
        byte[] lenBytes = new byte[4];
        int total = 0;
        while (total < 4) {
            int n = in.read(lenBytes, total, 4 - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }
        int packetLength = ((lenBytes[0] & 0xFF) << 24) | ((lenBytes[1] & 0xFF) << 16) |
                ((lenBytes[2] & 0xFF) << 8) | (lenBytes[3] & 0xFF);

        byte[] pkt = new byte[packetLength];
        total = 0;
        while (total < packetLength) {
            int n = in.read(pkt, total, packetLength - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }

        int padLen = pkt[0] & 0xFF;
        int payloadLen = packetLength - 1 - padLen;
        return java.util.Arrays.copyOfRange(pkt, 1, 1 + payloadLen);
    }

    private byte[] readFullPacket(Socket sock) throws IOException {
        InputStream in = sock.getInputStream();
        byte[] lenBytes = new byte[4];
        int total = 0;
        while (total < 4) {
            int n = in.read(lenBytes, total, 4 - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }
        int packetLength = ((lenBytes[0] & 0xFF) << 24) | ((lenBytes[1] & 0xFF) << 16) |
                ((lenBytes[2] & 0xFF) << 8) | (lenBytes[3] & 0xFF);

        byte[] pkt = new byte[4 + packetLength];
        System.arraycopy(lenBytes, 0, pkt, 0, 4);
        total = 0;
        while (total < packetLength) {
            int n = in.read(pkt, 4 + total, packetLength - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }
        return pkt;
    }

    private void sendPacket(Socket sock, byte[] payloadData) throws IOException {
        OutputStream out = sock.getOutputStream();
        int payloadLen = payloadData.length;
        int paddingLen = (8 - ((5 + payloadLen) % 8)) % 8;
        if (paddingLen < 4) paddingLen += 8;
        int packetLength = 1 + payloadLen + paddingLen;

        byte[] packet = new byte[4 + packetLength];
        ByteBuffer.wrap(packet).putInt(packetLength);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payloadData, 0, packet, 5, payloadLen);
        out.write(packet);
        out.flush();
    }

    private byte[] buildKexdhInit(byte[] pubKey) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(30); // MSG_KEX_ECDH_INIT
        baos.write((pubKey.length >> 24) & 0xFF);
        baos.write((pubKey.length >> 16) & 0xFF);
        baos.write((pubKey.length >> 8) & 0xFF);
        baos.write(pubKey.length & 0xFF);
        baos.write(pubKey);
        return baos.toByteArray();
    }

    private byte[] encodeEcPoint(ECPoint point, int fieldSize) {
        java.math.BigInteger x = point.getAffineX();
        java.math.BigInteger y = point.getAffineY();
        byte[] xBytes = x.toByteArray();
        byte[] yBytes = y.toByteArray();

        if (xBytes.length > fieldSize && xBytes[0] == 0) {
            xBytes = java.util.Arrays.copyOfRange(xBytes, 1, xBytes.length);
        }
        if (yBytes.length > fieldSize && yBytes[0] == 0) {
            yBytes = java.util.Arrays.copyOfRange(yBytes, 1, yBytes.length);
        }

        xBytes = padToLength(xBytes, fieldSize);
        yBytes = padToLength(yBytes, fieldSize);

        byte[] encoded = new byte[1 + fieldSize * 2];
        encoded[0] = 0x04;
        System.arraycopy(xBytes, 0, encoded, 1, fieldSize);
        System.arraycopy(yBytes, 0, encoded, 1 + fieldSize, fieldSize);
        return encoded;
    }

    private byte[] padToLength(byte[] bytes, int length) {
        if (bytes.length == length) return bytes;
        byte[] result = new byte[length];
        if (bytes.length > length) {
            System.arraycopy(bytes, bytes.length - length, result, 0, length);
        } else {
            System.arraycopy(bytes, 0, result, length - bytes.length, bytes.length);
        }
        return result;
    }

    private String bytesToHex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, data.length); i++) {
            sb.append(String.format("%02x ", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
