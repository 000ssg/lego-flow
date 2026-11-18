package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Capture wire bytes from standard OpenSSH client after cipher enablement.
 */
class SshPostKexCaptureTest {

    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;

    @Test
    void capturePostKexPackets() throws Exception {
        System.out.println("=== Capturing post-KEX packets from standard OpenSSH client ===");

        // Use standard ssh client to capture full exchange
        ProcessBuilder pb = new ProcessBuilder(
            "ssh", "-vvv",
            "-p", String.valueOf(SSHD_PORT),
            "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "legoflow@localhost",
            "echo test"
        );
        pb.redirectErrorStream(true);
        Process proc = pb.start();

        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        String line;
        int packetCount = 0;
        while ((line = reader.readLine()) != null) {
            if (line.contains("send packet") || line.contains("receive packet")) {
                System.out.println(line.trim());
                packetCount++;
                if (packetCount >= 20) break;
            }
        }

        proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        System.out.println("\n=== Capture complete ===");
    }
}