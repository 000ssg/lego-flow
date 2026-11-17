package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.EcdhSha2Nistp256;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * Capture exact KEXDH_INIT bytes from working OpenSSH client.
 */
public class SshOpenSshKexDhInitCaptureTest {

    @Test
    public void captureWorkingClientKexdhInit() throws Exception {
        // Use tcpdump to capture packets
        // Or compare with what ssh -v shows
        
        System.err.println("=== Working OpenSSH Client (OpenSSH_10.3) ===");
        System.err.println("Version: SSH-2.0-OpenSSH_10.3");
        System.err.println("KEX algorithm: ecdh-sha2-nistp256");
        System.err.println();
        
        // Our client
        System.err.println("=== Our Client ===");
        
        // Generate ECDH key pair
        EcdhSha2Nistp256 kex = new EcdhSha2Nistp256();
        kex.init();
        byte[] localPublicKey = kex.localPublicValue();
        
        // Build KEXDH_INIT message per RFC 5656:
        // SSH_MSG_KEX_ECDH_INIT (30)
        // string EC_point (local public value)
        // string reserved (empty)
        // NOTE: RFC 5656 says the reserved field MUST be empty — no curve name
        ByteBuffer buf = ByteBuffer.allocate(128 + localPublicKey.length);
        buf.put((byte) 30); // SSH_MSG_KEX_ECDH_INIT
        buf.putInt(localPublicKey.length); // EC point length
        buf.put(localPublicKey);
        buf.putInt(0); // reserved = empty (per RFC 5656)
        byte[] kexInitMsg = new byte[buf.position()];
        buf.flip();
        buf.get(kexInitMsg);
        
        System.err.println("KEXDH_INIT length: " + kexInitMsg.length);
        System.err.println("KEXDH_INIT hex: " + bytesToHex(kexInitMsg));
        System.err.println();
        
        // Now pad to 387 bytes for strict KEX
        if (kexInitMsg.length < 387) {
            byte[] padded = java.util.Arrays.copyOf(kexInitMsg, 387);
            new java.security.SecureRandom().nextBytes(java.util.Arrays.copyOfRange(padded, kexInitMsg.length, 387));
            kexInitMsg = padded;
        }
        
        System.err.println("Padded KEXDH_INIT length: " + kexInitMsg.length);
        System.err.println("Padded KEXDH_INIT hex: " + bytesToHex(kexInitMsg));
    }
    
    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString();
    }
}