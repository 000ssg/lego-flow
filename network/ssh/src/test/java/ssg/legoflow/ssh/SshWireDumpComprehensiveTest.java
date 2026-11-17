package ssg.legoflow.ssh;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.junit.jupiter.api.*;

import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.auth.*;

/**
 * Comprehensive wire dump comparison between reference SSH client and lego-flow SSH client.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class SshWireDumpComprehensiveTest {

    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;
    private static final String SSHD_USER = "legoflow";
    private static final String SSHD_PASSWORD = "legoflow";

    @Test
    @Order(1)
    void testDumpReferenceClient() throws Exception {
        skipIfSshdNotAvailable();

        System.err.println("[DUMP] === REFERENCE SSH CLIENT WIRE DUMP ===");

        int proxyPort = findFreePort();
        ProcessBuilder pb = new ProcessBuilder("python3",
            "/Users/sergey.sidorov/work/projects/github/lego-flow/network/ssh/src/test/resources/capture_ssh_proxy.py",
            String.valueOf(proxyPort));
        pb.redirectErrorStream(true);
        Process proxy = pb.start();
        Thread.sleep(500);

        List<String> cmd = new ArrayList<>();
        cmd.add("ssh");
        cmd.add("-v");
        cmd.add("-o");
        cmd.add("StrictHostKeyChecking=no");
        cmd.add("-o");
        cmd.add("UserKnownHostsFile=/dev/null");
        cmd.add("-p");
        cmd.add(String.valueOf(proxyPort));
        cmd.add(SSHD_USER + "@" + "localhost");
        cmd.add("echo test");

        Process ssh = Runtime.getRuntime().exec(cmd.toArray(new String[0]));
        ssh.waitFor();

        BufferedReader errReader = new BufferedReader(new InputStreamReader(ssh.getErrorStream()));
        String line;
        while ((line = errReader.readLine()) != null) {
            if (line.contains("kex") || line.contains("KEX") || line.contains("algorithm")) {
                System.err.println("[REF-DEBUG] " + line);
            }
        }

        BufferedReader proxyReader = new BufferedReader(new InputStreamReader(proxy.getInputStream()));
        List<String> proxyOutput = new ArrayList<>();
        while ((line = proxyReader.readLine()) != null) {
            proxyOutput.add(line);
            System.err.println("[REF-PROXY] " + line);
        }

        proxy.destroy();
        ssh.destroy();

        System.err.println("[DUMP] Reference client completed. Captured " + proxyOutput.size() + " lines");
    }

    @Test
    @Order(2)
    void testDumpOurClient() throws Exception {
        skipIfSshdNotAvailable();

        System.err.println("[DUMP] === LEGO-FLOW SSH CLIENT WIRE DUMP ===");

        int proxyPort = findFreePort();
        ProcessBuilder pb = new ProcessBuilder("python3",
            "/Users/sergey.sidorov/work/projects/github/lego-flow/network/ssh/src/test/resources/capture_ssh_proxy.py",
            String.valueOf(proxyPort));
        pb.redirectErrorStream(true);
        Process proxy = pb.start();
        Thread.sleep(500);

        try (SshClient client = new SshClient()) {
            try {
                client.connect(SSHD_HOST, proxyPort);
                System.err.println("[OUR] Connected successfully!");

                try {
                    AuthResult result = client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
                    if (result instanceof AuthResult.Success) {
                        System.err.println("[OUR] Authenticated successfully!");
                        SessionChannel channel = client.openSession();
                        System.err.println("[OUR] Session opened!");
                    } else {
                        System.err.println("[OUR] Auth failed: " + result);
                    }
                } catch (Exception e) {
                    System.err.println("[OUR] Session failed: " + e.getMessage());
                    e.printStackTrace();
                }
            } catch (Exception e) {
                System.err.println("[OUR] Connection failed: " + e.getMessage());
                e.printStackTrace();
            }
        }

        BufferedReader proxyReader = new BufferedReader(new InputStreamReader(proxy.getInputStream()));
        String ourLine;
        while ((ourLine = proxyReader.readLine()) != null) {
            System.err.println("[OUR-PROXY] " + ourLine);
        }

        proxy.destroy();
    }

    private static void skipIfSshdNotAvailable() throws Exception {
        try (Socket socket = new Socket(SSHD_HOST, SSHD_PORT)) {
            socket.setSoTimeout(2000);
            java.io.InputStream in = socket.getInputStream();
            byte[] buf = new byte[100];
            int n = in.read(buf);
            String version = new String(buf, 0, n, StandardCharsets.US_ASCII);
            System.err.println("[DUMP] OpenSSH server available: " + version.trim());
        } catch (Exception e) {
            assumeFalse(true, "OpenSSH server not available: " + e.getMessage());
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
