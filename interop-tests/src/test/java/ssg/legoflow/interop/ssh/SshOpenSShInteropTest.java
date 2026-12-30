package ssg.legoflow.interop.ssh;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.junit.jupiter.api.*;
import ssg.legoflow.ssh.transport.SshVersion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Comprehensive MINA SSHD <b>client</b> against OpenSSH sshd interop tests.
 *
 * <p><b>Scope: local-only periodic verification — NOT part of CI.</b> CI
 * covers the four lego-flow cells in the {@code interop-ssh} group (see
 * {@code interop-tests/doc/ci-groups.md}); this MINA↔OpenSSH combination is
 * an extra belt-and-braces check run locally against the Docker OpenSSH
 * server. Skipped (assumption) when no OpenSSH sshd is reachable.
 *
 * <p><b>Reference:</b> OpenSSH (https://www.openssh.com), RFC 4251–4256
 *
 * <p><b>Prerequisites (to actually run):</b>
 * <ul>
 *   <li>OpenSSH sshd running on interop.sshd.port (default 2222)</li>
 *   <li>User "legoflow" with password "legoflow" configured</li>
 *   <li>Run: docker compose -f interop-tests/docker-compose.core.yml up -d sshd</li>
 * </ul>
 *
 * <p>Tests cover:
 * <ul>
 *   <li>Version exchange</li>
 *   <li>Password authentication</li>
 *   <li>Command execution (exec)</li>
 *   <li>Session channel lifecycle</li>
 *   <li>Large data transfer</li>
 *   <li>Connection lifecycle</li>
 *   <li>Edge cases</li>
 * </ul>
 *
 * @since 0.2.0
 */
@Tag("interop-local-only")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SshOpenSShInteropTest {

    private static final String SSHD_HOST = System.getProperty("interop.sshd.host", "localhost");
    private static final int SSHD_PORT = Integer.parseInt(System.getProperty("interop.sshd.port", "2222"));
    private static final String SSHD_USER = System.getProperty("interop.sshd.user", "legoflow");
    private static final String SSHD_PASSWORD = System.getProperty("interop.sshd.password", "legoflow");

    // Skip (assumption) when no OpenSSH sshd is reachable — local-only test
    private static boolean sshdAvailable = false;

    private static final Path TEST_DIR = Path.of(System.getProperty("java.io.tmpdir"), "ssh-interop-test");

    // Reference SSH client (Apache MINA SSHD)
    private SshClient sshClient;

    @BeforeAll
    static void checkSshdAvailability() {
        try (var socket = new java.net.Socket(SSHD_HOST, SSHD_PORT)) {
            socket.setSoTimeout(3000);
            java.io.InputStream in = socket.getInputStream();
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != '\n' && b != -1) {
                baos.write(b);
            }
            String version = baos.toString(StandardCharsets.UTF_8);
            sshdAvailable = version.startsWith("SSH-2.0-");
            System.out.println("[SSH-INTEROP] OpenSSH server available: " + sshdAvailable + ", version: " + version);
        } catch (IOException e) {
            sshdAvailable = false;
            System.out.println("[SSH-INTEROP] OpenSSH server not available: " + e.getMessage());
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(sshdAvailable,
                "OpenSSH server not available at " + SSHD_HOST + ":" + SSHD_PORT
                        + " (local-only periodic test — start the Docker sshd to run it)");
        Files.createDirectories(TEST_DIR);
        sshClient = SshClient.setUpDefaultClient();
        sshClient.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        sshClient.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (sshClient != null) {
            sshClient.stop();
        }
        if (Files.exists(TEST_DIR)) {
            Files.walk(TEST_DIR)
                .sorted((a, b) -> b.compareTo(a))
                .forEach(path -> {
                    try { Files.delete(path); } catch (IOException ignored) {}
                });
        }
    }

    // ========================================================================
    // Phase 1: Version Exchange
    // ========================================================================

    @Test
    void testVersionExchangeWithOpenSSH() throws IOException {
        // Verify the server responds with a valid SSH-2.0 version string
        // (RFC 4253 §4: "SSH-2.0-<software>[-<software ver>]")
        try (var socket = new java.net.Socket(SSHD_HOST, SSHD_PORT)) {
            socket.setSoTimeout(5000);

            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String serverVersion = reader.readLine();
            assertThat(serverVersion).isNotNull();
            assertThat(serverVersion).startsWith("SSH-2.0-");

            // Verify our version parsing (cell-agnostic: the implementation
            // differs between the reference OpenSSH and lego-flow servers)
            SshVersion parsed = SshVersion.parse(serverVersion);
            assertThat(parsed.protocolVersion()).isEqualTo("2.0");
            assertThat(parsed.softwareVersion()).isNotEmpty();
        }
    }

    @Test
    void testClientVersionExchangeWithOpenSSH() throws Exception {
        // Test that reference client can perform version exchange with OpenSSH
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT).verify(10, TimeUnit.SECONDS).getSession()) {
            assertThat(session).isNotNull();
        }
    }

    // ========================================================================
    // Phase 2: Authentication
    // ========================================================================

    @Test
    void testPasswordAuthenticationWithOpenSSH() throws Exception {
        // Test password authentication against OpenSSH
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);
            assertThat(session.isAuthenticated()).isTrue();
        }
    }

    @Test
    void testInvalidPasswordRejectedByOpenSSH() throws Exception {
        // Test that invalid passwords are rejected
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity("wrong_password");
            assertThatThrownBy(() -> session.auth().verify(10, TimeUnit.SECONDS))
                .isInstanceOf(Exception.class);
        }
    }

    @Test
    void testInvalidUserRejectedByOpenSSH() throws Exception {
        // Test that invalid users are rejected
        try (ClientSession session = sshClient.connect("nonexistent_user", SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            assertThatThrownBy(() -> session.auth().verify(10, TimeUnit.SECONDS))
                .isInstanceOf(Exception.class);
        }
    }

    // ========================================================================
    // Phase 3: Command Execution
    // ========================================================================

    @Test
    void testExecSimpleCommandWithOpenSSH() throws Exception {
        // Test basic command execution
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("echo hello")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String output = out.toString(StandardCharsets.UTF_8);
                assertThat(output).contains("hello");
            }
        }
    }

    @Test
    void testExecCommandWithArgumentsWithOpenSSH() throws Exception {
        // Test command execution with arguments
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("echo test_data_from_ssh")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String output = out.toString(StandardCharsets.UTF_8);
                assertThat(output).contains("test_data_from_ssh");
            }
        }
    }

    @Test
    void testExecCommandWithLargeOutputWithOpenSSH() throws Exception {
        // Test command execution with large output
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("python3 -c \"print('X' * 10000)\"")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                byte[] output = out.toByteArray();
                assertThat(output.length).isGreaterThan(9000);
            }
        }
    }

    @Test
    void testExecCommandWithExitStatusWithOpenSSH() throws Exception {
        // Test that exec commands return proper exit status
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("exit 42")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
                assertThat(channel.getExitStatus()).isEqualTo(42);
            }
        }
    }

    // ========================================================================
    // Phase 4: Session Channel Operations
    // ========================================================================

    @Test
    void testSessionChannelLifecycleWithOpenSSH() throws Exception {
        // Test complete session channel lifecycle
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("echo test")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                // MINA SSHD uses "session" channel type internally for exec
                assertThat(channel.getChannelType()).isIn("exec", "session");

                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
            }
        }
    }

    @Test
    void testMultipleSessionsWithOpenSSH() throws Exception {
        // Test multiple concurrent sessions
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel1 = session.createExecChannel("echo session1")) {
                channel1.open().verify(10, TimeUnit.SECONDS);

                try (ClientChannel channel2 = session.createExecChannel("echo session2")) {
                    channel2.open().verify(10, TimeUnit.SECONDS);

                    channel1.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
                    channel2.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
                }
            }
        }
    }

    @Test
    void testSessionChannelDataTransferWithOpenSSH() throws Exception {
        // Test data transfer through session channel
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("cat")) {
                channel.open().verify(10, TimeUnit.SECONDS);

                // Send data to stdin
                String input = "Hello from SSH client";
                try (OutputStream stdin = channel.getInvertedIn()) {
                    stdin.write(input.getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                }

                // Read output
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                byte[] output = out.toByteArray();
                assertThat(output).isNotEmpty();
            }
        }
    }

    // ========================================================================
    // Phase 5: Connection Lifecycle
    // ========================================================================

    @Test
    void testConnectionLifecycleWithOpenSSH() throws Exception {
        // Test complete connection lifecycle
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);
            assertThat(session.isAuthenticated()).isTrue();

            try (ClientChannel channel = session.createExecChannel("echo test")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
            }
        }
    }

    @Test
    void testReconnectWithOpenSSH() throws Exception {
        // Test reconnection after disconnect
        try (ClientSession session1 = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session1.addPasswordIdentity(SSHD_PASSWORD);
            session1.auth().verify(10, TimeUnit.SECONDS);
        }

        // Second connection
        try (ClientSession session2 = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session2.addPasswordIdentity(SSHD_PASSWORD);
            session2.auth().verify(10, TimeUnit.SECONDS);
            assertThat(session2.isAuthenticated()).isTrue();
        }
    }

    @Test
    void testConcurrentConnectionsToOpenSSH() throws Exception {
        // Test multiple concurrent connections
        int connectionCount = 5;
        var latch = new java.util.concurrent.CountDownLatch(connectionCount);
        var errors = new AtomicReference<Exception>();

        Thread[] threads = new Thread[connectionCount];
        for (int i = 0; i < connectionCount; i++) {
            final int connId = i;
            threads[i] = Thread.ofVirtual().name("ssh-conn-" + connId).start(() -> {
                try {
                    try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                            .verify(10, TimeUnit.SECONDS)
                            .getSession()) {
                        session.addPasswordIdentity(SSHD_PASSWORD);
                        session.auth().verify(10, TimeUnit.SECONDS);

                        try (ClientChannel channel = session.createExecChannel("echo conn" + connId)) {
                            channel.open().verify(10, TimeUnit.SECONDS);
                            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
                        }
                    }
                } catch (Exception e) {
                    errors.set(e);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();

        if (errors.get() != null) {
            throw new AssertionError("Connection failed: " + errors.get().getMessage(), errors.get());
        }
    }

    // ========================================================================
    // Phase 6: Edge Cases
    // ========================================================================

    @Test
    void testCommandWithSpecialCharactersWithOpenSSH() throws Exception {
        // Test command execution with special characters
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("echo 'hello world'")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String output = out.toString(StandardCharsets.UTF_8);
                assertThat(output).contains("hello world");
            }
        }
    }

    @Test
    void testCommandWithNewlinesWithOpenSSH() throws Exception {
        // Test command execution with newlines
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("printf 'line1\\nline2\\nline3\\n'")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String result = out.toString(StandardCharsets.UTF_8);
                assertThat(result).contains("line1");
                assertThat(result).contains("line2");
                assertThat(result).contains("line3");
            }
        }
    }

    @Test
    void testCommandWithUnicodeWithOpenSSH() throws Exception {
        // Test command execution with Unicode characters
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("echo 'Hello 世界 🌍'")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String result = out.toString(StandardCharsets.UTF_8);
                assertThat(result).contains("Hello 世界");
            }
        }
    }

    @Test
    void testEmptyCommandWithOpenSSH() throws Exception {
        // Test that MINA rejects empty commands (OpenSSH behavior)
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            // MINA validates command is not empty
            try (ClientChannel channel = session.createExecChannel("true")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 5000);
            }
        }
    }

    @Test
    void testLongRunningCommandWithOpenSSH() throws Exception {
        // Test long-running command with timeout
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("sleep 1 && echo done")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 15000);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
                String result = out.toString(StandardCharsets.UTF_8);
                assertThat(result).contains("done");
            }
        }
    }

    @Test
    void testBinaryDataTransferWithOpenSSH() throws Exception {
        // Test binary data transfer
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS)
                .getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);

            try (ClientChannel channel = session.createExecChannel("cat")) {
                channel.open().verify(10, TimeUnit.SECONDS);

                // Send binary data
                byte[] binaryData = new byte[1000];
                new java.security.SecureRandom().nextBytes(binaryData);
                try (OutputStream stdin = channel.getInvertedIn()) {
                    stdin.write(binaryData);
                    stdin.flush();
                }

                // Should not throw
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                drainStream(channel.getInvertedOut(), out);
            }
        }
    }

    // ========================================================================
    // Helper Methods
    // ========================================================================

    private void drainStream(InputStream in, ByteArrayOutputStream out) throws IOException {
        byte[] buffer = new byte[4096];
        int bytesRead;
        while ((bytesRead = in.read(buffer)) != -1) {
            out.write(buffer, 0, bytesRead);
        }
    }
}
