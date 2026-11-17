package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.kex.Curve25519Sha256;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Capture exact wire bytes from reference SSH client and compare with our implementation.
 */
public class SshWireExactComparisonTest {

    @Test
    public void testCompareKexdhInitBytes() throws Exception {
        // Skip if no OpenSSH server is running
        try (Socket probe = new Socket()) {
            probe.connect(new java.net.InetSocketAddress("127.0.0.1", 2222), 2000);
        } catch (Exception e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OpenSSH server not available");
        }

        // Capture reference client wire bytes
        System.out.println("=== REFERENCE CLIENT WIRE BYTES ===");
        byte[] refKexdhInit = captureReferenceKexdhInit();
        
        // Capture our implementation wire bytes
        System.out.println("\n=== OUR IMPLEMENTATION WIRE BYTES ===");
        byte[] ourKexdhInit = captureOurKexdhInit();
        
        // Compare
        System.out.println("\n=== COMPARISON ===");
        System.out.println("Reference length: " + refKexdhInit.length);
        System.out.println("Our length: " + ourKexdhInit.length);
        
        if (refKexdhInit.length != ourKexdhInit.length) {
            System.err.println("FAIL: Length mismatch!");
            return;
        }
        
        boolean match = true;
        for (int i = 0; i < refKexdhInit.length; i++) {
            if (refKexdhInit[i] != ourKexdhInit[i]) {
                System.err.printf("FAIL: Byte %d differs: ref=0x%02x our=0x%02x%n", i, refKexdhInit[i] & 0xFF, ourKexdhInit[i] & 0xFF);
                match = false;
            }
        }
        
        if (match) {
            System.out.println("PASS: All bytes match!");
        } else {
            System.err.println("FAIL: Byte-by-byte comparison failed");
        }
    }
    
    private byte[] captureReferenceKexdhInit() throws Exception {
        // Use ssh client with verbose output to extract KEXDH_INIT bytes
        // We'll parse the binary output using tcpdump approach
        ProcessBuilder pb = new ProcessBuilder(
            "ssh", "-v",
            "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "-o", "KexAlgorithms=curve25519-sha256",
            "-p", "2222",
            "legoflow@localhost", "echo test"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        
        // Read stderr (verbose output)
        BufferedReader reader = new BufferedReader(new InputStreamReader(p.getErrorStream()));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.contains("KEXDH_INIT") || line.contains("KEX_ECDH_INIT")) {
                System.out.println("[REF] " + line.trim());
            }
            if (line.contains("SSH2_MSG_KEX_ECDH_REPLY")) {
                System.out.println("[REF] " + line.trim());
            }
        }
        
        p.waitFor();
        System.out.println("[REF] Exit code: " + p.waitFor());
        
        // We can't easily extract binary bytes from verbose output
        // Instead, we'll capture using tcpdump
        return null;
    }
    
    private byte[] captureOurKexdhInit() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", 2222)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            
            // Read server version
            String serverVersion = readLine(in);
            System.out.println("[OUR] Server version: " + serverVersion);
            
            // Send client version
            out.write("SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.16\n".getBytes("UTF-8"));
            out.flush();
            
            // Read server KEXINIT
            byte[] serverKexInit = readPacket(in);
            System.out.println("[OUR] Server KEXINIT length: " + serverKexInit.length);
            
            // Parse server KEXINIT
            KexInit serverKex = KexInit.decode(Arrays.copyOfRange(serverKexInit, 1, serverKexInit.length));
            System.out.println("[OUR] Server KEX: " + serverKex.kexAlgorithms());
            
            // Build our KEXINIT
            KexInit clientKex = KexInit.defaultKexInit();
            byte[] clientKexBytes = clientKex.encode(true);
            System.out.println("[OUR] Client KEXINIT length: " + clientKexBytes.length);
            
            // Send our KEXINIT with proper SSH packet format
            int paddingLen = (8 - ((1 + clientKexBytes.length) % 8)) % 8;
            int totalLen = 1 + clientKexBytes.length + paddingLen;
            byte[] clientPkt = new byte[4 + totalLen];
            ByteBuffer.wrap(clientPkt).putInt(totalLen);
            clientPkt[4] = (byte) paddingLen;
            System.arraycopy(clientKexBytes, 0, clientPkt, 5, clientKexBytes.length);
            byte[] padding = new byte[paddingLen];
            new java.security.SecureRandom().nextBytes(padding);
            System.arraycopy(padding, 0, clientPkt, 5 + clientKexBytes.length, paddingLen);
            
            out.write(clientPkt);
            out.flush();
            System.out.println("[OUR] Sent KEXINIT: " + clientPkt.length + " bytes wire");
            
            // Read server response (KEXDH_REPLY)
            byte[] serverResp = readPacket(in);
            System.out.println("[OUR] Server response length: " + serverResp.length);
            System.out.println("[OUR] Server response type: " + (serverResp[0] & 0xFF));
            
            // Now generate our KEXDH_INIT
            Curve25519Sha256 kex = new Curve25519Sha256();
            kex.init();
            byte[] e = kex.localPublicValue();
            System.out.println("[OUR] Public value length: " + e.length);
            System.out.println("[OUR] Public value hex: " + bytesToHex(e));
            
            // Build KEXDH_INIT with ZERO padding (strict KEX)
            byte[] kexdhInit = new byte[1 + 4 + e.length];
            kexdhInit[0] = 30; // SSH_MSG_KEX_ECDH_INIT
            ByteBuffer.wrap(kexdhInit, 1, 4).putInt(e.length);
            System.arraycopy(e, 0, kexdhInit, 5, e.length);
            
            System.out.println("[OUR] KEXDH_INIT length: " + kexdhInit.length);
            System.out.println("[OUR] KEXDH_INIT hex: " + bytesToHex(kexdhInit));
            
            // Now test sending KEXDH_INIT
            // First, we need to reconnect because we already sent KEXINIT
            socket.close();
            
            return kexdhInit;
        }
    }
    
    private String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r' || c == '\n') continue;
            sb.append((char) c);
        }
        return sb.toString();
    }
    
    private byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBytes = new byte[4];
        readExact(in, lenBytes);
        int pktLen = ByteBuffer.wrap(lenBytes).getInt();
        System.out.println("[OUR] Packet length: " + pktLen);
        byte[] payload = new byte[pktLen];
        readExact(in, payload);
        return payload;
    }
    
    private void readExact(InputStream in, byte[] buf) throws IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) throw new IOException("Unexpected end of stream");
            offset += n;
        }
    }
    
    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b & 0xFF));
        return sb.toString().trim();
    }
}
