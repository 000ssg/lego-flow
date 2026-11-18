package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;
import ssg.legoflow.ssh.transport.SshTransport;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Debug test to capture and decrypt actual server packets during interop test.
 */
class SshServerPacketCaptureTest {

    @Test
    void captureAndDecryptServerPacket() throws Exception {
        // Connect to server
        Socket socket = new Socket("localhost", 2222);
        socket.setSoTimeout(10000);
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();

        // Read server version
        byte[] serverVersion = new byte[256];
        int len = in.read(serverVersion);
        String sv = new String(serverVersion, 0, len).trim();
        System.err.println("[TEST] Server version: " + sv);

        // Send client version
        String cv = "SSH-2.0-LegoFlow-SSH-0.2.0\n";
        out.write(cv.getBytes());
        out.flush();

        // Read KEXINIT from server
        byte[] kexInit = readPacket(in);
        System.err.println("[TEST] Server KEXINIT type=" + (kexInit[0] & 0xFF));

        // Send KEXINIT from client (simplified)
        byte[] clientKexInit = buildClientKexInit();
        writePacket(out, clientKexInit);

        // Read KEXDH_REPLY from server
        byte[] kexReply = readPacket(in);
        System.err.println("[TEST] Server KEXDH_REPLY type=" + (kexReply[0] & 0xFF));

        // Send KEXDH_INIT from client (simplified)
        byte[] clientKexInitMsg = buildClientKexdhInit();
        writePacket(out, clientKexInitMsg);

        // Read NEWKEYS from server
        byte[] newkeys = readPacket(in);
        System.err.println("[TEST] Server NEWKEYS type=" + (newkeys[0] & 0xFF));

        // Now read the next packet from server (this should be the encrypted one)
        System.err.println("[TEST] About to read encrypted packet...");
        byte[] encryptedData = readWirePacket(in);
        System.err.println("[TEST] Encrypted data len=" + encryptedData.length);
        System.err.println("[TEST] Encrypted data first8=" + Arrays.toString(Arrays.copyOf(encryptedData, 8)));
        System.err.println("[TEST] Encrypted data hex=" + bytesToHex(encryptedData, Math.min(64, encryptedData.length)));

        // Try to decrypt with different keys/nonces
        // These are the actual keys from the interop test
        byte[] s2cKey = hexToBytes("87a362408c901b91e88bbd88cfe08b41");
        byte[] s2cIv = hexToBytes("aff3e1ef61708b9853a32cec");

        Aes128Gcm cipher = new Aes128Gcm();
        cipher.init(s2cKey, s2cIv, false);

        // Try different AAD values
        for (int seq = 0; seq <= 2; seq++) {
            for (int aadVal : new int[]{32, 48, 304}) {
                byte[] aad = ByteBuffer.allocate(4).putInt(aadVal).array();
                cipher.setSequenceNumber(seq);
                cipher.setAad(aad);
                try {
                    byte[] decrypted = cipher.decrypt(encryptedData);
                    System.err.println("[TEST] SUCCESS! seq=" + seq + " aad=" + aadVal + " decrypted=" + bytesToHex(decrypted, Math.min(64, decrypted.length)));
                } catch (Exception e) {
                    System.err.println("[TEST] FAILED seq=" + seq + " aad=" + aadVal + ": " + e.getMessage());
                }
            }
        }

        socket.close();
    }

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] prefix = readExact(in, 4);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        System.err.println("[TEST] packetLength=" + packetLength);
        byte[] paddingLen = readExact(in, 1);
        int paddingLength = paddingLen[0] & 0xFF;
        byte[] payload = readExact(in, packetLength - 1);
        return Arrays.copyOfRange(payload, 0, payload.length - paddingLength);
    }

    private byte[] readWirePacket(InputStream in) throws IOException {
        return readExact(in, 324); // Read the full encrypted packet
    }

    private void writePacket(OutputStream out, byte[] payload) throws IOException {
        int packetLength = 4 + payload.length;
        byte[] prefix = ByteBuffer.allocate(4).putInt(packetLength).array();
        out.write(prefix);
        out.write(payload);
        out.flush();
    }

    private byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) break;
            total += n;
        }
        if (total < len) {
            throw new IOException("Expected " + len + " bytes, got " + total);
        }
        return buf;
    }

    private byte[] buildClientKexInit() {
        // Simplified KEXINIT
        byte[] msg = new byte[384];
        msg[0] = 20; // KEXINIT
        // Fill with random padding
        new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(msg, 1, 384));
        return msg;
    }

    private byte[] buildClientKexdhInit() {
        // Simplified KEXDH_INIT
        byte[] msg = new byte[76];
        msg[0] = 30; // KEX_ECDH_INIT
        msg[1] = 0; msg[2] = 0; msg[3] = 72; // length
        msg[4] = 5; // padding length
        // Fill with random padding
        new java.security.SecureRandom().nextBytes(Arrays.copyOfRange(msg, 5, 76));
        return msg;
    }

    private String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, bytes.length); i++) {
            sb.append(String.format("%02x ", bytes[i] & 0xFF));
        }
        return sb.toString().trim();
    }

    private static byte[] hexToBytes(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int pos = i * 2;
            bytes[i] = (byte) ((Character.digit(hex.charAt(pos), 16) << 4)
                             | Character.digit(hex.charAt(pos + 1), 16));
        }
        return bytes;
    }
}
