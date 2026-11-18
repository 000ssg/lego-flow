package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Captures wire bytes from both standard SSH client and lego-flow client
 * to compare and identify format differences.
 */
class SshWireCaptureDebugTest {

    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;

    @Test
    void compareWireBytes() throws Exception {
        // Capture standard SSH client bytes using subprocess
        System.out.println("=== Standard SSH Client ===");
        String[] cmd = {
            "ssh", "-vvv",
            "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "-p", String.valueOf(SSHD_PORT),
            "legoflow@localhost", "echo test"
        };
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = readStream(p.getInputStream());
        p.waitFor();
        
        // Parse KEXINIT from verbose output
        System.out.println(output);
    }
    
    private String readStream(InputStream is) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int len;
        while ((len = is.read(buffer)) > 0) {
            buf.write(buffer, 0, len);
        }
        return buf.toString();
    }
}
