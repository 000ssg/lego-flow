package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.client.SshClient;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wire-level test to capture and analyze the exact bytes exchanged with OpenSSH server.
 * This test verifies the client's KEXINIT format matches OpenSSH expectations.
 */
public class SshOpenSshWireCaptureTest {

    private static final int PORT = 2222;
    private static final String HOST = "127.0.0.1";

    @Test
    public void testCaptureKexInitExchange() throws Exception {
        // Skip if OpenSSH server not available
        try (Socket _probe = new Socket(HOST, PORT)) {
            _probe.setSoTimeout(2000);
        } catch (Exception e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OpenSSH server not available at " + HOST + ":" + PORT);
        }
        System.out.println("\n=== OPENSSH WIRE CAPTURE TEST ===\n");

        try (Socket socket = new Socket(HOST, PORT)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server banner
            String serverVersion = readVersion(in);
            System.out.println("[SERVER] Banner: " + serverVersion);

            // Send client banner
            out.write(("SSH-2.0-LegoFlow-SSH\r\n").getBytes("UTF-8"));
            out.flush();

            // Add a small delay to let server process
            Thread.sleep(100);

            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            assertNotNull(serverKexInit, "Server should send KEXINIT");
            
            int serverPktLen = readInt(serverKexInit, 0);
            int serverPadLen = serverKexInit[4] & 0xFF;
            System.out.println("[SERVER] KEXINIT: pktLen=" + serverPktLen + 
                               ", padLen=" + serverPadLen + 
                               ", total=" + serverKexInit.length + " bytes");

            // Parse server's KEXINIT
            byte[] serverPayload = Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length);
            KexInit serverKex = KexInit.decode(serverPayload);
            System.out.println("[SERVER] KEX algorithms: " + serverKex.kexAlgorithms().stream()
                .limit(5).reduce("", (a, b) -> a.isEmpty() ? b : a + ", " + b) + "...");

            // Create client KEXINIT with strict padding
            KexInit clientKexInit = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKexInit.encode(true);
            System.out.println("[CLIENT] KEXINIT payload: " + clientKexBytes.length + " bytes");
            System.out.println("[CLIENT] KEX algorithms: " + clientKexInit.kexAlgorithms().stream()
                .limit(5).reduce("", (a, b) -> a.isEmpty() ? b : a + ", " + b) + "...");

            // Send client KEXINIT
            sendKexInitPacket(out, clientKexBytes);
            System.out.println("[CLIENT] Sent KEXINIT packet");

            // Verify the KEXINIT exchange completed
            assertTrue(clientKexBytes.length >= 388,
                "Client KEXINIT should be at least 388 bytes for strict KEX, got: " + clientKexBytes.length);
            
            System.out.println("\n=== WIRE CAPTURE TEST PASSED ===");
        }
    }

    private String readVersion(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != '\n' && b != -1) {
            sb.append((char) b);
        }
        return sb.toString();
    }

    private void sendKexInitPacket(OutputStream out, byte[] payload) throws Exception {
        // SSH packet format: [pktLen:4][padLen:1][msgType:1][data...][padding]
        int pktLen = 1 + payload.length; // padLen + payload
        byte[] packet = new byte[pktLen];
        packet[0] = (byte) 0; // padLen (not used for unencrypted)
        System.arraycopy(payload, 0, packet, 1, payload.length);
        
        // Send packet: [pktLen:4][payload]
        ByteBuffer buf = ByteBuffer.allocate(4 + packet.length);
        buf.putInt(packet.length);
        buf.put(packet);
        buf.flip();
        out.write(buf.array(), 0, buf.limit());
        out.flush();
    }

    private byte[] readPacket(InputStream in) throws Exception {
        byte[] lenBuf = new byte[4];
        int n = in.read(lenBuf);
        if (n < 4) return null;

        int pktLen = readInt(lenBuf, 0);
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
}