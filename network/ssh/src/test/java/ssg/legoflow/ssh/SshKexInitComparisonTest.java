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
 * Compare our KEXINIT with reference SSH client.
 */
public class SshKexInitComparisonTest {
    
    @Test
    public void compareKexInitWithReference() throws Exception {
        // Capture reference client KEXINIT using a proxy
        String host = "localhost";
        int port = 2222;
        
        System.out.println("[PROXY] Connecting to " + host + ":" + port);
        
        Socket socket = new Socket(host, port);
        socket.setSoTimeout(10000);
        socket.setTcpNoDelay(true);
        
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        
        // Read server version
        String serverVersion = readLine(in);
        System.out.println("[PROXY] Server version: '" + serverVersion + "'");
        
        // Send client version matching reference
        writeLine(out, "SSH-2.0-OpenSSH_10.3p1");
        System.out.println("[PROXY] Sent client version");
        
        // Read server KEXINIT
        byte[] serverKexInit = readPacket(in);
        System.out.println("[PROXY] Received server KEXINIT, len=" + serverKexInit.length);
        
        // Send our KEXINIT
        KexInit clientKex = KexInit.defaultKexInit();
        byte[] clientKexBytes = clientKex.encode(true);
        System.out.println("[PROXY] Our KEXINIT len=" + clientKexBytes.length);
        System.out.println("[PROXY] Our KEXINIT hex: " + bytesToHex(clientKexBytes));
        
        sendPacket(out, clientKexBytes);
        System.out.println("[PROXY] Sent our KEXINIT");
        
        // Read response
        byte[] response = readPacket(in);
        System.out.println("[PROXY] Received response, type=" + response[0] + ", len=" + response.length);
        System.out.println("[PROXY] Response hex: " + bytesToHex(response));
        
        if (response[0] == 31) {
            System.out.println("[PROXY] SUCCESS: Received KEX_ECDH_REPLY");
        } else if (response[0] == 20) {
            System.out.println("[PROXY] ERROR: Received DEBUG");
            System.out.println("[PROXY] Debug: " + new String(Arrays.copyOfRange(response, 1, response.length)));
        } else {
            System.out.println("[PROXY] ERROR: Unexpected response type: " + response[0]);
        }
        
        socket.close();
    }
    
    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r' || c == '\n') {
                int next;
                while ((next = in.read()) != -1 && next != '\n') {}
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
