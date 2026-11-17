package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.service.passthrough.Direction;
import ssg.legoflow.service.passthrough.PassThroughConnection;
import ssg.legoflow.service.passthrough.WireCaptureInterceptor;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.SshClientConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SSH wire capture test using PassThroughConnection.
 */
class SshWireCaptureTest {

    private static final Logger LOG = LoggerFactory.getLogger(SshWireCaptureTest.class);
    private static final int PASS_THROUGH_PORT = 2223;
    private static final String SSHD_HOST = "localhost";
    private static final int SSHD_PORT = 2222;
    private static final String SSHD_USER = "legoflow";
    private static final String SSHD_PASSWORD = "legoflow";

    @Test
    void testCaptureReferenceClientPackets() throws Exception {
        if (!isSshServerAvailable(SSHD_HOST, SSHD_PORT)) {
            LOG.warn("OpenSSH server not available at {}:{}, skipping", SSHD_HOST, SSHD_PORT);
            return;
        }

        WireCaptureInterceptor capture = new WireCaptureInterceptor();
        PassThroughConnection passThrough = new PassThroughConnection();
        passThrough.addRoute(PASS_THROUGH_PORT, new InetSocketAddress(SSHD_HOST, SSHD_PORT));
        passThrough.addInterceptor(capture);

        try {
            passThrough.start();
            System.out.println("PassThroughConnection started on port " + PASS_THROUGH_PORT);

            // Verify it's listening
            Thread.sleep(1000);
            System.out.println("PassThroughConnection running: " + passThrough.isRunning());

            // Give it time to start
            Thread.sleep(500);

            // Connect using reference SSH client via subprocess
            ProcessBuilder pb = new ProcessBuilder(
                "ssh", "-v",
                "-p", String.valueOf(PASS_THROUGH_PORT),
                "-o", "StrictHostKeyChecking=no",
                "-o", "UserKnownHostsFile=/dev/null",
                SSHD_USER + "@" + "localhost",
                "echo test"
            );
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            // Wait for SSH to complete with timeout
            boolean finished = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                System.out.println("SSH command timed out");
            } else {
                int exitCode = proc.exitValue();
                System.out.println("Reference SSH exit code: " + exitCode);
            }

            List<WireCaptureInterceptor.WireEntry> captures = capture.getEntries();
            System.out.println("Captured " + captures.size() + " wire events");

            for (int i = 0; i < captures.size(); i++) {
                WireCaptureInterceptor.WireEntry cap = captures.get(i);
                System.out.println("Capture[" + i + "]: direction=" + cap.direction() + ", len=" + cap.data().length);
                System.out.println("Capture[" + i + "]: hex=" + bytesToHex(cap.data(), 200));
            }

            // Find and analyze KEXDH_INIT packet
            for (WireCaptureInterceptor.WireEntry cap : captures) {
                if (cap.direction() == Direction.LOCAL_TO_REMOTE && cap.data().length >= 9) {
                    byte[] data = cap.data();
                    int packetLength = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16) |
                                       ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
                    int paddingLength = data[4] & 0xFF;
                    int msgType = data[5] & 0xFF;

                    System.out.println("Packet: packetLength=" + packetLength + ", paddingLength=" + paddingLength + ", msgType=" + msgType);

                    if (msgType == 30) {
                        System.out.println("Found reference KEXDH_INIT packet!");
                        System.out.println("  packet_length: " + packetLength);
                        System.out.println("  padding_length: " + paddingLength);
                        System.out.println("  reserved string length: " + (((data[6] & 0xFF) << 24) | ((data[7] & 0xFF) << 16) |
                                 ((data[8] & 0xFF) << 8) | (data[9] & 0xFF)));
                        System.out.println("  Q_C length: " + (((data[10] & 0xFF) << 24) | ((data[11] & 0xFF) << 16) |
                                 ((data[12] & 0xFF) << 8) | (data[13] & 0xFF)));
                        System.out.println("  Q_C first byte: 0x" + String.format("%02x", data[14] & 0xFF));
                    }
                }
            }

        } finally {
            passThrough.close();
        }
    }

    @Test
    void testCaptureLegoFlowClientPackets() throws Exception {
        if (!isSshServerAvailable(SSHD_HOST, SSHD_PORT)) {
            LOG.warn("OpenSSH server not available at {}:{}, skipping", SSHD_HOST, SSHD_PORT);
            return;
        }

        WireCaptureInterceptor capture = new WireCaptureInterceptor();
        PassThroughConnection passThrough = new PassThroughConnection();
        passThrough.addRoute(PASS_THROUGH_PORT, new InetSocketAddress(SSHD_HOST, SSHD_PORT));
        passThrough.addInterceptor(capture);

        try {
            passThrough.start();
            LOG.info("PassThroughConnection started on port {}", PASS_THROUGH_PORT);

            try (SshClient client = new SshClient(SshClientConfig.builder().build())) {
                client.connect("localhost", PASS_THROUGH_PORT);
                assertTrue(client.isConnected(), "Client should be connected");

                AuthResult result = client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
                assertTrue(result instanceof AuthResult.Success,
                        "Authentication should succeed: " + result);

                LOG.info("Client connected and authenticated successfully");
            }

            List<WireCaptureInterceptor.WireEntry> captures = capture.getEntries();
            LOG.info("Captured {} wire events", captures.size());

            for (int i = 0; i < captures.size(); i++) {
                WireCaptureInterceptor.WireEntry cap = captures.get(i);
                LOG.info("Capture[{}]: direction={}, len={}", i, cap.direction(), cap.data().length);
                LOG.info("Capture[{}]: hex={}", i, bytesToHex(cap.data(), 200));
            }

            // Find and analyze KEXDH_INIT packet
            for (WireCaptureInterceptor.WireEntry cap : captures) {
                if (cap.direction() == Direction.LOCAL_TO_REMOTE && cap.data().length >= 15) {
                    byte[] data = cap.data();
                    int packetLength = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16) |
                                       ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
                    int paddingLength = data[4] & 0xFF;
                    int msgType = data[5] & 0xFF;

                    LOG.info("Packet: packetLength={}, paddingLength={}, msgType={}",
                            packetLength, paddingLength, msgType);

                    if (msgType == 30) {
                        LOG.info("Found lego-flow KEXDH_INIT packet!");
                        LOG.info("  packet_length: {}", packetLength);
                        LOG.info("  padding_length: {}", paddingLength);
                        LOG.info("  reserved string length: {}", ((data[6] & 0xFF) << 24) | ((data[7] & 0xFF) << 16) |
                                 ((data[8] & 0xFF) << 8) | (data[9] & 0xFF));
                        LOG.info("  Q_C length: {}", ((data[10] & 0xFF) << 24) | ((data[11] & 0xFF) << 16) |
                                 ((data[12] & 0xFF) << 8) | (data[13] & 0xFF));
                        LOG.info("  Q_C first byte: 0x{:02x}", data[14] & 0xFF);
                    }
                }
            }

        } finally {
            passThrough.close();
        }
    }

    private boolean isSshServerAvailable(String host, int port) {
        try {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 2000);
            socket.close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(len, bytes.length);
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02x ", bytes[i] & 0xFF));
        }
        return sb.toString().trim();
    }
}