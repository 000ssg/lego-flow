package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransport;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to capture and compare KEXDH_INIT bytes from our implementation vs expected format.
 */
public class SshKexdhInitCaptureTest {

    @Test
    void captureKexdhInitBytes() throws Exception {
        // Create a mock server that captures the KEXDH_INIT
        ServerSocket serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();

        Thread serverThread = new Thread(() -> {
            try (Socket clientSocket = serverSocket.accept()) {
                InputStream in = clientSocket.getInputStream();
                OutputStream out = clientSocket.getOutputStream();

                // Send version
                out.write(("SSH-2.0-OpenSSH_8.9p1\r\n").getBytes());
                out.flush();

                // Read client version
                byte[] versionBuf = new byte[256];
                int len = in.read(versionBuf);
                String clientVersion = new String(Arrays.copyOf(versionBuf, len)).trim();

                // Send server KEXINIT
                KexInit serverKexInit = createServerKexInit();
                byte[] serverKexBytes = serverKexInit.encode(false);
                sendPacket(out, serverKexBytes);

                // Read client KEXINIT
                byte[] clientKexBytes = readPacket(in);
                KexInit clientKexInit = KexInit.decode(clientKexBytes);

                // Read client KEXDH_INIT and close connection
                byte[] kexdhInit = readPacket(in);
                System.out.println("[SERVER] Captured KEXDH_INIT: " + kexdhInit.length + " bytes");
                System.out.println("[SERVER] KEXDH_INIT hex: " + bytesToHex(kexdhInit, 100));

                // Send disconnect
                byte[] disconnect = new byte[]{1, 0, 0, 0, 0, 0, 0, 0};
                out.write(disconnect);
                out.flush();
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        serverThread.start();

        try {
            Thread.sleep(100);

            // Connect as client
            Socket clientSocket = new Socket("localhost", port);
            InputStream in = clientSocket.getInputStream();
            OutputStream out = clientSocket.getOutputStream();

            // Send version
            out.write(("SSH-2.0-OpenSSH_10.3\r\n").getBytes());
            out.flush();

            // Read server version
            byte[] versionBuf = new byte[256];
            int len = in.read(versionBuf);
            String serverVersion = new String(Arrays.copyOf(versionBuf, len)).trim();

            // Send client KEXINIT
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            sendPacket(out, clientKexBytes);

            // Read server KEXINIT
            byte[] serverKexBytes = readPacket(in);
            KexInit serverKexInit = KexInit.decode(serverKexBytes);

            // Generate ECDH key pair
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keyPair = kpg.generateKeyPair();

            ECPublicKey pub = (ECPublicKey) keyPair.getPublic();
            byte[] publicKey = encodeEcPoint(pub.getW(), 32);

            // Build KEXDH_INIT
            ByteBuffer buf = ByteBuffer.allocate(128 + publicKey.length);
            buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
            writeBinary(buf, publicKey);
            byte[] kexdhInitPayload = new byte[buf.position()];
            buf.flip();
            buf.get(kexdhInitPayload);

            // Pad to 383 bytes for strict KEX
            if (kexdhInitPayload.length < 383) {
                byte[] padded = Arrays.copyOf(kexdhInitPayload, 383);
                new java.security.SecureRandom().nextBytes(
                    Arrays.copyOfRange(padded, kexdhInitPayload.length, 383));
                kexdhInitPayload = padded;
            }

            System.out.println("[CLIENT] Sending KEXDH_INIT: " + kexdhInitPayload.length + " bytes");
            System.out.println("[CLIENT] KEXDH_INIT hex: " + bytesToHex(kexdhInitPayload, 100));

            sendPacket(out, kexdhInitPayload);

            // Wait for server to respond
            Thread.sleep(500);

            clientSocket.close();
        } finally {
            serverSocket.close();
            serverThread.join(1000);
        }
    }

    private void sendPacket(OutputStream out, byte[] payload) throws Exception {
        int paddingLen = 8 - ((5 + payload.length) % 8);
        if (paddingLen < 4) paddingLen += 8;
        int packetLength = 1 + payload.length + paddingLen;

        byte[] packet = new byte[4 + packetLength];
        ByteBuffer.wrap(packet).putInt(packetLength);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 0, packet, 5, payload.length);
        if (paddingLen > 0) {
            new java.security.SecureRandom().nextBytes(
                Arrays.copyOfRange(packet, 5 + payload.length, 4 + packetLength));
        }
        out.write(packet);
        out.flush();
    }

    private byte[] readPacket(InputStream in) throws Exception {
        byte[] lenBytes = new byte[4];
        readExact(in, lenBytes);
        int packetLength = ByteBuffer.wrap(lenBytes).getInt();

        byte[] paddingLenBytes = new byte[1];
        readExact(in, paddingLenBytes);
        int paddingLength = paddingLenBytes[0] & 0xFF;

        byte[] payload = new byte[packetLength - 1];
        readExact(in, payload);
        return payload;
    }

    private void readExact(InputStream in, byte[] buf) throws Exception {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) throw new Exception("Unexpected end of stream");
            offset += n;
        }
    }

    private KexInit createServerKexInit() {
        byte[] cookie = new byte[16];
        new java.security.SecureRandom().nextBytes(cookie);
        return new KexInit(
            cookie,
            Arrays.asList("curve25519-sha256", "ecdh-sha2-nistp256", "diffie-hellman-group14-sha256"),
            Arrays.asList("ssh-ed25519", "rsa-sha2-256"),
            Arrays.asList("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com"),
            Arrays.asList("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com"),
            Arrays.asList("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            Arrays.asList("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            Arrays.asList("none"),
            Arrays.asList("none"),
            Arrays.asList(),
            Arrays.asList(),
            false
        );
    }

    private byte[] encodeEcPoint(java.security.spec.ECPoint point, int fieldSize) {
        byte[] x = toFixedLength(point.getAffineX().toByteArray(), fieldSize);
        byte[] y = toFixedLength(point.getAffineY().toByteArray(), fieldSize);
        byte[] encoded = new byte[1 + fieldSize * 2];
        encoded[0] = 0x04;
        System.arraycopy(x, 0, encoded, 1, fieldSize);
        System.arraycopy(y, 0, encoded, 1 + fieldSize, fieldSize);
        return encoded;
    }

    private byte[] toFixedLength(byte[] bytes, int length) {
        if (bytes.length == length) return bytes;
        if (bytes.length > length) return Arrays.copyOfRange(bytes, bytes.length - length, bytes.length);
        byte[] result = new byte[length];
        System.arraycopy(bytes, 0, result, length - bytes.length, bytes.length);
        return result;
    }

    private void writeBinary(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }

    private String bytesToHex(byte[] data, int maxLen) {
        StringBuilder sb = new StringBuilder();
        int len = Math.min(data.length, maxLen);
        for (int i = 0; i < len; i++) {
            sb.append(String.format("%02x ", data[i] & 0xFF));
        }
        if (data.length > maxLen) {
            sb.append("... (" + (data.length - maxLen) + " more bytes)");
        }
        return sb.toString().trim();
    }
}
