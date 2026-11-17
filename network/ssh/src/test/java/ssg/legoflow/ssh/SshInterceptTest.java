package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.kex.Curve25519Sha256;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Intercept SSH connection to capture exact wire bytes and compare with reference.
 */
public class SshInterceptTest {
    
    @Test
    public void testInterceptKexdhInit() throws Exception {
        // Use the Docker OpenSSH server directly
        String host = "localhost";
        int port = 2222;
        
        System.out.println("[INTERCEPT] Connecting to " + host + ":" + port);
        
        Socket socket = new Socket(host, port);
        socket.setSoTimeout(10000);
        socket.setTcpNoDelay(true);
        
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        
        // Read server version
        String serverVersion = readLine(in);
        System.out.println("[INTERCEPT] Server version: '" + serverVersion + "'");
        
        // Send client version
        writeLine(out, "SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.18");
        System.out.println("[INTERCEPT] Sent client version");
        
        // Read server KEXINIT
        System.out.println("[INTERCEPT] Reading server KEXINIT...");
        System.out.println("[INTERCEPT] Socket input available: " + in.available());
        byte[] serverKexInit = readPacket(in);
        System.out.println("[INTERCEPT] Received KEXINIT, len=" + serverKexInit.length);
        System.out.println("[INTERCEPT] KEXINIT first 50 bytes: " + Arrays.toString(Arrays.copyOf(serverKexInit, 50)));
        
        KexInit serverKex = KexInit.decode(serverKexInit);
        System.out.println("[INTERCEPT] Server KEX: " + serverKex.kexAlgorithms());
        
        // Build client KEXINIT
        KexInit clientKex = KexInit.defaultKexInit();
        byte[] clientKexBytes = clientKex.encode(true);
        System.out.println("[INTERCEPT] Client KEXINIT len=" + clientKexBytes.length);
        System.out.println("[INTERCEPT] Client KEXINIT first 50 bytes: " + Arrays.toString(Arrays.copyOf(clientKexBytes, 50)));
        
        sendPacket(out, clientKexBytes);
        System.out.println("[INTERCEPT] Sent client KEXINIT");
        
        // Generate client public value
        Curve25519Sha256 kex = new Curve25519Sha256();
        kex.init();
        byte[] clientPub = kex.localPublicValue();
        System.out.println("[INTERCEPT] Client public value len=" + clientPub.length);
        System.out.println("[INTERCEPT] Client public value hex: " + bytesToHex(clientPub));
        
        // Build KEXDH_INIT with ZERO padding (strict KEX)
        byte[] kexdhInit = buildKexdhInit(clientPub);
        System.out.println("[INTERCEPT] KEXDH_INIT len=" + kexdhInit.length);
        System.out.println("[INTERCEPT] KEXDH_INIT hex: " + bytesToHex(kexdhInit));
        System.out.println("[INTERCEPT] KEXDH_INIT first 10 bytes: " + Arrays.toString(Arrays.copyOf(kexdhInit, 10)));
        
        sendPacket(out, kexdhInit);
        System.out.println("[INTERCEPT] Sent KEXDH_INIT");
        
        // Read KEXDH_REPLY (should be message 31)
        byte[] response = readPacket(in);
        System.out.println("[INTERCEPT] Received response, type=" + response[0] + ", len=" + response.length);
        System.out.println("[INTERCEPT] Response hex: " + bytesToHex(response));
        
        if (response[0] == 31) {
            System.out.println("[INTERCEPT] SUCCESS: Received KEX_ECDH_REPLY");
            
            // Continue with NEWKEYS exchange
            sendPacket(out, new byte[]{21});
            System.out.println("[INTERCEPT] Sent NEWKEYS");
            
            byte[] newkeys = readPacket(in);
            System.out.println("[INTERCEPT] Received NEWKEYS, type=" + newkeys[0]);
            
            // Send SERVICE_REQUEST
            byte[] svcReq = buildServiceRequest("ssh-userauth");
            sendPacket(out, svcReq);
            System.out.println("[INTERCEPT] Sent SERVICE_REQUEST");
            
            byte[] svcAccept = readPacket(in);
            System.out.println("[INTERCEPT] Received SERVICE_ACCEPT, type=" + svcAccept[0]);
            
            System.out.println("\n=== SUCCESS ===");
        } else if (response[0] == 20) {
            System.out.println("[INTERCEPT] ERROR: Received DEBUG message");
            System.out.println("[INTERCEPT] Debug message: " + new String(Arrays.copyOfRange(response, 1, response.length)));
        } else if (response[0] == 6) {
            System.out.println("[INTERCEPT] ERROR: Received UNEXPECTED message type 6 (SERVICE_ACCEPT)");
        } else {
            System.out.println("[INTERCEPT] ERROR: Unexpected message type: " + response[0]);
        }
        
        socket.close();
    }
    
    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r' || c == '\n') {
                // Skip rest of line ending
                int next;
                while ((next = in.read()) != -1 && next != '\n') {
                    // skip
                }
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }
    
    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes("UTF-8"));
        out.flush();
    }
    
    private static byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBytes = new byte[4];
        readExact(in, lenBytes);
        int pktLen = ByteBuffer.wrap(lenBytes).getInt();
        // pktLen includes: padding_length (1 byte) + payload + padding
        // We need to read all of it, then extract just the payload
        byte[] packet = new byte[pktLen];
        readExact(in, packet);
        int paddingLen = packet[0] & 0xFF;
        int payloadLen = pktLen - paddingLen - 1;
        byte[] payload = new byte[payloadLen];
        System.arraycopy(packet, 1, payload, 0, payloadLen);
        return payload;
    }
    
    private static void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int pktLen = payload.length;
        int paddingLen = (8 - ((1 + pktLen) % 8)) % 8;
        int totalLen = 1 + pktLen + paddingLen;
        byte[] packet = new byte[4 + totalLen];
        ByteBuffer.wrap(packet).putInt(totalLen);
        packet[4] = (byte) paddingLen;
        System.arraycopy(payload, 0, packet, 5, pktLen);
        if (paddingLen > 0) {
            new java.security.SecureRandom().nextBytes(
                java.util.Arrays.copyOfRange(packet, 5 + pktLen, 4 + totalLen));
        }
        out.write(packet);
        out.flush();
        System.out.println("[PACKET] Sent: " + packet.length + " bytes wire, payload=" + pktLen + ", padding=" + paddingLen);
        System.out.println("[PACKET] First 10 bytes: " + Arrays.toString(Arrays.copyOf(packet, 10)));
    }
    
    private static byte[] buildKexdhInit(byte[] clientPub) {
        ByteBuffer buf = ByteBuffer.allocate(128);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        SshTransportCodec.writeBinary(buf, clientPub);
        byte[] result = new byte[buf.position()];
        buf.flip();
        buf.get(result);
        return result;
    }
    
    private static byte[] buildServiceRequest(String service) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            baos.write(5); // SSH_MSG_SERVICE_REQUEST
            byte[] svcBytes = service.getBytes("UTF-8");
            byte[] lenBytes = ByteBuffer.allocate(4).putInt(svcBytes.length).array();
            baos.write(lenBytes);
            baos.write(svcBytes);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return baos.toByteArray();
    }
    
    private static void readExact(InputStream in, byte[] buf) throws IOException {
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
