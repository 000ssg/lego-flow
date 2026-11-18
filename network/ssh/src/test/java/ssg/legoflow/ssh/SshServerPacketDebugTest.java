package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.SshClientConfig;
import ssg.legoflow.ssh.transport.SshTransport;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Debug test to capture wire bytes after cipher switch.
 */
public class SshServerPacketDebugTest {

    @Test
    void debugServerPacketAfterCipherSwitch() throws Exception {
        // Start the OpenSSH server
        ProcessBuilder pb = new ProcessBuilder("docker", "run", "-d",
            "--name", "lego-flow-sshd",
            "--network", "host",
            "lego-flow-ssh-server");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        try {
            // Wait for server to start
            Thread.sleep(2000);

            // Connect to the server
            Socket socket = new Socket("localhost", 2222);
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read server version
            byte[] versionBuf = new byte[256];
            int n = in.read(versionBuf);
            String serverVersion = new String(Arrays.copyOf(versionBuf, n), StandardCharsets.UTF_8).trim();
            System.out.println("Server version: " + serverVersion);

            // Send client version
            String clientVersion = "SSH-2.0-LegoFlow-SSH-Test";
            out.write((clientVersion + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            // Read server KEXINIT
            ByteArrayOutputStream kexInitBuf = new ByteArrayOutputStream();
            // Read packet length
            byte[] lenBuf = new byte[4];
            readExact(in, lenBuf);
            int kexInitLen = ByteBuffer.wrap(lenBuf).getInt();
            System.out.println("Server KEXINIT length: " + kexInitLen);
            // Read KEXINIT payload (excluding length field)
            byte[] kexInitPayload = new byte[kexInitLen];
            readExact(in, kexInitPayload);
            System.out.println("Server KEXINIT first 20 bytes: " + bytesToHex(Arrays.copyOf(kexInitPayload, 20)));

            // Now let's use the actual SshClient to do the full handshake
            // and capture what we receive after cipher switch
            System.out.println("\n=== Now running full SshClient handshake ===");

            // Use the existing interop test infrastructure
            SshOpenSshClientInteropTest test = new SshOpenSshClientInteropTest();
            // Run the test and capture output
            test.testVersionExchangeWithOpenSSH();
            System.out.println("Test completed!");
        } finally {
            // Cleanup
            new ProcessBuilder("docker", "rm", "-f", "lego-flow-sshd").start().waitFor();
        }
    }

    private void readExact(InputStream in, byte[] buf) throws IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n < 0) throw new IOException("Unexpected EOF");
            offset += n;
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}
