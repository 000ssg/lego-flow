package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;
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
 * Reversed approach: start with working reference, gradually replace with lego-flow.
 */
class SshReversedApproachTest {

    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;

    private static boolean isSshdAvailable() {
        try (Socket sock = new Socket(SSHD_HOST, SSHD_PORT)) {
            sock.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    @org.junit.jupiter.api.Disabled
    void testRawSocketWithLegoFlowKex() throws Exception {
        // Connect and perform KEX manually to trace exact issue
        Socket sock = new Socket(SSHD_HOST, SSHD_PORT);
        sock.setSoTimeout(10000);
        
        // Read banner
        BufferedReader bannerReader = new BufferedReader(new InputStreamReader(sock.getInputStream()));
        String banner = bannerReader.readLine();
        System.out.println("Banner: " + banner);
        
        // Send client version
        sock.getOutputStream().write(("SSH-2.0-LegoFlow-SSH\r\n").getBytes());
        sock.getOutputStream().flush();
        
        // Read server KEXINIT using codec
        byte[] serverKexInit = readPacket(sock);
        System.out.println("Server KEXINIT raw bytes: " + serverKexInit.length);
        System.out.println("Server KEXINIT first 20 bytes: " + bytesToHex(serverKexInit, 20));

        // readPacket returns the packet content: [1 byte pad len][payload][pad][MAC]
        // For unencrypted packets, MAC is empty, so it's [1 byte pad len][payload][pad]
        int padLen = serverKexInit[0] & 0xFF;
        int msgType = serverKexInit[1] & 0xFF;
        System.out.println("Pad len: " + padLen + ", Msg type: " + msgType);

        // Extract payload (skip pad len byte)
        int payloadLen = serverKexInit.length - padLen - 1; // -1 for pad len byte
        byte[] payload = java.util.Arrays.copyOfRange(serverKexInit, 1, 1 + payloadLen);

        // Parse the payload
        ByteBuffer buf = ByteBuffer.wrap(payload);
        System.out.println("Payload length: " + payloadLen);
        System.out.println("First 50 bytes of payload: " + bytesToHex(payload, 50));

        // Skip message type (already read as msgType)
        buf.get(); // skip msg type byte

        byte[] cookie = new byte[16];
        buf.get(cookie);
        System.out.println("Cookie: " + bytesToHex(cookie, 16));

        String serverKexAlgos = SshTransportCodec.readString(buf);
        System.out.println("Server KEX algos: " + serverKexAlgos);
        System.out.println("Server has kex-strict-s: " + serverKexAlgos.contains("kex-strict-s"));

        String serverHostKeyAlgos = SshTransportCodec.readString(buf);
        System.out.println("Server host key algos: " + serverHostKeyAlgos);

        String serverEncAlgos = SshTransportCodec.readString(buf);
        String serverEncAlgos2 = SshTransportCodec.readString(buf);
        String serverMACAlgos = SshTransportCodec.readString(buf);
        String serverMACAlgos2 = SshTransportCodec.readString(buf);
        String serverCompAlgos = SshTransportCodec.readString(buf);
        String serverCompAlgos2 = SshTransportCodec.readString(buf);
        String serverLangAlgos = SshTransportCodec.readString(buf);
        String serverLangAlgos2 = SshTransportCodec.readString(buf);

        boolean firstKexFollows = buf.get() != 0;
        System.out.println("firstKexPacketFollows: " + firstKexFollows);
        
        // Send client KEXINIT
        KexInit clientKex = KexInit.defaultKexInit();
        byte[] clientKexBytes = clientKex.encode(true); // Pad to 388 bytes for strict KEX
        System.out.println("\nClient KEXINIT payload length: " + clientKexBytes.length);
        System.out.println("Client KEXINIT first 20 bytes: " + bytesToHex(clientKexBytes, 20));
        System.out.println("Client KEX algos: " + clientKex.kexAlgorithms());
        sendPacket(sock, clientKexBytes);
        System.out.println("Client KEXINIT sent");

        // Also send KEXDH_INIT immediately (as reference client does with firstKexPacketFollows)
        // Wait a bit for server to process
        Thread.sleep(100);

        // Try to read any response
        System.out.println("\nChecking for any pending data...");
        sock.setSoTimeout(1000);
        int available = sock.getInputStream().available();
        System.out.println("Available bytes: " + available);

        // Wait for server response
        System.out.println("\nWaiting for server response...");
        try {
            sock.setSoTimeout(3000);
            byte[] response = readPacket(sock);
            System.out.println("Server response type: " + (response[0] & 0xFF));
            System.out.println("Server response length: " + response.length);
            System.out.println("Server response first 50 bytes: " + bytesToHex(response, 50));

            if (response[0] == 1) {
                ByteBuffer respBuf = ByteBuffer.wrap(response);
                respBuf.get(); // skip msg type
                int reason = respBuf.getInt();
                String desc = SshTransportCodec.readString(respBuf);
                System.out.println("DISCONNECT: reason=" + reason + " desc=" + desc);
            }
        } catch (SocketTimeoutException e) {
            System.out.println("Timeout (expected for firstKexPacketFollows=0)");
        }
        
        // Generate ECDH keypair
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = kpg.generateKeyPair();
        ECPublicKey pubKey = (ECPublicKey) keyPair.getPublic();
        byte[] pubBytes = encodeEcPoint(pubKey.getW(), 32);
        System.out.println("\nPublic key length: " + pubBytes.length);
        System.out.println("Public key first 20 bytes: " + bytesToHex(pubBytes, 20));
        
        // Send KEXECDH_INIT (same as lego-flow)
        byte[] kexECDHInit = buildKexECDHInit(pubBytes);
        System.out.println("\nKEXECDH_INIT length: " + kexECDHInit.length);
        System.out.println("KEXECDH_INIT first 20 bytes: " + bytesToHex(kexECDHInit, 20));
        sendPacket(sock, kexECDHInit);
        
        // Wait for KEXECDH_REPLY
        System.out.println("\nWaiting for KEXECDH_REPLY...");
        try {
            byte[] response = readPacket(sock);
            System.out.println("Response type: " + (response[0] & 0xFF));
            System.out.println("Response length: " + response.length);
            
            if (response[0] == 31) {
                System.out.println("SUCCESS: Received KEX_ECDH_REPLY");
            } else if (response[0] == 1) {
     ByteBuffer respBuf = ByteBuffer.wrap(response);
     respBuf.get(); // skip msg type
     int reason = respBuf.getInt();
     String desc = SshTransportCodec.readString(respBuf);
     System.out.println("FAIL: DISCONNECT reason=" + reason + " desc=" + desc);
 }
        } catch (SocketTimeoutException e) {
            System.out.println("FAIL: Timeout - server closed connection");
        }
        
        sock.close();
    }

    @Test
    @org.junit.jupiter.api.Disabled
    void testReferenceClientWorks() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
            "ssh", "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "-p", String.valueOf(SSHD_PORT),
            "legoflow@localhost", "echo test"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        assertThat(output).contains("test");
        System.out.println("Reference client works");
    }

    // Helper methods
    private byte[] readPacket(Socket sock) throws IOException {
        InputStream in = sock.getInputStream();
        byte[] data = new byte[4];
        int total = 0;
        while (total < 4) {
            int n = in.read(data, total, 4 - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }
        int pktLen = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16) | 
                     ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
        
        byte[] pkt = new byte[pktLen];
        total = 0;
        while (total < pktLen) {
            int n = in.read(pkt, total, pktLen - total);
            if (n == -1) throw new IOException("Unexpected EOF");
            total += n;
        }
        return pkt;
    }

    private void sendPacket(Socket sock, byte[] payloadData) throws IOException {
        OutputStream out = sock.getOutputStream();
        // SSH packet format: [4 bytes length][1 byte pad len][payload][pad][MAC]
        // For unencrypted: length = padLen + payloadLen + padLen + MACLen (0)
        int payloadLen = payloadData.length;
        int padLen = 16 - ((payloadLen + 1) % 16); // minimum 16 bytes padding for unencrypted
        if (padLen < 4) padLen += 16; // ensure at least 4 bytes
        int totalLen = 1 + payloadLen + padLen; // length field = padLen + payloadLen + padLen

        // Write length
        byte[] lenBytes = new byte[4];
        lenBytes[0] = (byte) ((totalLen >> 24) & 0xFF);
        lenBytes[1] = (byte) ((totalLen >> 16) & 0xFF);
        lenBytes[2] = (byte) ((totalLen >> 8) & 0xFF);
        lenBytes[3] = (byte) (totalLen & 0xFF);
        out.write(lenBytes);

        // Write padding length
        out.write(padLen);

        // Write payload
        out.write(payloadData);

        // Write padding
        byte[] padding = new byte[padLen];
        new SecureRandom().nextBytes(padding);
        out.write(padding);

        out.flush();
    }

    private String readString(ByteBuffer buf) {
        int len = buf.getInt() & 0xFFFFFFFF;
        if (len > 100000) {
            throw new IllegalArgumentException("Invalid string length: " + len);
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes);
    }

    private byte[] buildKexECDHInit(byte[] pubKey) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(30); // MSG_KEX_ECDH_INIT
        writeBinary(baos, new byte[0]); // reserved empty string
        writeBinary(baos, pubKey);
        
        byte[] result = baos.toByteArray();
        
        // Pad to 388 bytes for strict KEX
        if (result.length < 388) {
            byte[] padded = new byte[388];
            System.arraycopy(result, 0, padded, 0, result.length);
            new SecureRandom().nextBytes(padded);
            System.arraycopy(result, 0, padded, 0, result.length);
            return padded;
        }
        return result;
    }

    private void writeBinary(OutputStream out, byte[] data) throws IOException {
        out.write((data.length >> 24) & 0xFF);
        out.write((data.length >> 16) & 0xFF);
        out.write((data.length >> 8) & 0xFF);
        out.write(data.length & 0xFF);
        out.write(data);
    }

    private byte[] encodeEcPoint(ECPoint point, int fieldSize) {
        byte[] x = toFixedLength(point.getAffineX().toByteArray(), fieldSize);
        byte[] y = toFixedLength(point.getAffineY().toByteArray(), fieldSize);
        byte[] encoded = new byte[1 + fieldSize * 2];
        encoded[0] = 0x04;
        System.arraycopy(x, 0, encoded, 1, fieldSize);
        System.arraycopy(y, 0, encoded, 1 + fieldSize, fieldSize);
        return encoded;
    }

    private byte[] toFixedLength(byte[] bytes, int length) {
        if (bytes.length == length) {
            return bytes;
        }
        if (bytes.length > length) {
            return java.util.Arrays.copyOfRange(bytes, bytes.length - length, bytes.length);
        }
        byte[] result = new byte[length];
        System.arraycopy(bytes, 0, result, length - bytes.length, bytes.length);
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
