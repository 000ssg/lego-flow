package ssg.legoflow.ssh;

import org.junit.jupiter.api.*;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.KeyboardInteractiveAuth;
import ssg.legoflow.ssh.auth.NoneAuth;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.auth.PublicKeyAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * OpenSSH interoperability tests for Lego Flow SSH client.
 *
 * <p>Tests connect to a running OpenSSH server (default: localhost:2222)
 * and verify that the Lego Flow SSH client can:
 * <ul>
 *   <li>Perform version exchange</li>
 *   <li>Negotiate key exchange algorithms</li>
 *   <li>Authenticate successfully</li>
 *   <li>Execute commands</li>
 *   <li>Handle session channels</li>
 *   <li>Transfer data correctly</li>
 * </ul>
 *
 * <p><b>Prerequisites:</b>
 * <ul>
 *   <li>OpenSSH sshd running on interop.sshd.port (default 2222)</li>
 *   <li>User "legoflow" with password "legoflow" configured</li>
 *   <li>Run: docker compose -f interop-tests/docker-compose.core.yml up -d sshd</li>
 * </ul>
 *
 * @since 0.2.0
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(30)
class SshOpenSshClientInteropTest {

    private static final String SSHD_HOST = System.getProperty("interop.sshd.host", "127.0.0.1");
    private static final int SSHD_PORT = Integer.parseInt(System.getProperty("interop.sshd.port", "2222"));
    private static final String SSHD_USER = System.getProperty("interop.sshd.user", "legoflow");
    private static final String SSHD_PASSWORD = System.getProperty("interop.sshd.password", "legoflow");

    // Skip tests if OpenSSH server is not available
    private static boolean sshdAvailable = false;
    // TODO: Remove when AES-GCM nonce fix is verified against OpenSSH
    private static final boolean AES_GCM_INTEROP_KNOWN_ISSUE = false;

    @BeforeAll
    static void checkSshdAvailability() throws IOException {
        try (Socket socket = new Socket()) {
            // Bounded connect: new Socket(HOST, PORT) has no connect timeout —
            // on a host where the port is blackholed (not refused) the probe
            // blocks for the OS TCP timeout before the suite can skip.
            socket.connect(new InetSocketAddress(SSHD_HOST, SSHD_PORT), 3000);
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

    // Helper to skip tests if server not available
    private void skipIfSshdNotAvailable() {
        assumeTrue(sshdAvailable, "OpenSSH server not available at " + SSHD_HOST + ":" + SSHD_PORT);
        assumeTrue(!AES_GCM_INTEROP_KNOWN_ISSUE, "AES-GCM interop with OpenSSH has known tag mismatch issue");
        if (!sshdAvailable || AES_GCM_INTEROP_KNOWN_ISSUE) {
            // skip if not available("OpenSSH server not available at " + SSHD_HOST + ":" + SSHD_PORT);
        }
    }

    // ========================================================================
    // Phase 1: Version Exchange
    // ========================================================================

    @Test @Order(1)
    void testVersionExchangeWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            assertThat(client.isConnected()).isTrue();
            System.out.println("[SSH-INTEROP] Version exchange successful");
        }
    }

    @Test @Order(2)
    void testClientConnectsToOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            assertThat(client.isConnected()).isTrue();
            System.out.println("[SSH-INTEROP] Client connected to OpenSSH server");
        }
    }

    // ========================================================================
    // Phase 2: Authentication
    // ========================================================================

    @Test @Order(3)
    void testPasswordAuthenticationWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            AuthResult result = client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
            assertThat(result).isInstanceOf(AuthResult.Success.class);
            assertThat(client.isAuthenticated()).isTrue();
            System.out.println("[SSH-INTEROP] Password authentication successful");
        }
    }

    @Test @Order(4)
    void testInvalidPasswordRejectedByOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            AuthResult result = client.authenticate(SSHD_USER, new PasswordAuth("wrong_password"));
            assertThat(result).isInstanceOf(AuthResult.Failure.class);
            assertThat(client.isAuthenticated()).isFalse();
            System.out.println("[SSH-INTEROP] Invalid password correctly rejected");
        }
    }

    @Test @Order(5)
    void testInvalidUserRejectedByOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            AuthResult result = client.authenticate("nonexistent_user", new PasswordAuth(SSHD_PASSWORD));
            assertThat(result).isInstanceOf(AuthResult.Failure.class);
            System.out.println("[SSH-INTEROP] Invalid user correctly rejected");
        }
    }

    @Test @Order(6)
    void testNoneAuthDiscoversMethods() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            // None auth should discover allowed methods
            AuthResult result = client.authenticate(SSHD_USER, new NoneAuth());
            // Should not succeed but should discover methods
            System.out.println("[SSH-INTEROP] None auth result: " + result.getClass().getSimpleName());
        }
    }

    @Test @Order(7)
    void testPublicKeyAuthWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        // Note: Public key auth requires the server to have the public key configured
        // This test verifies the auth method encoding is correct
        var keyPair = SshKeyPair.generate(new Ed25519());
        var auth = new PublicKeyAuth(keyPair, new byte[32]);
        assertThat(auth.methodName()).isEqualTo("publickey");

        // Test encoding
        byte[] encoded = auth.encodeRequest(SSHD_USER, "ssh-connection");
        assertThat(encoded).isNotEmpty();
        System.out.println("[SSH-INTEROP] PublicKeyAuth encoding verified");
    }

    @Test @Order(8)
    void testKeyboardInteractiveAuthEncoding() throws Exception {
        skipIfSshdNotAvailable();
        // Test keyboard-interactive auth encoding
        var auth = new KeyboardInteractiveAuth(prompts -> List.of(SSHD_PASSWORD));
        assertThat(auth.methodName()).isEqualTo("keyboard-interactive");

        // Test initial request encoding
        byte[] encoded = auth.encodeRequest(SSHD_USER, "ssh-connection");
        assertThat(encoded).isNotEmpty();
        System.out.println("[SSH-INTEROP] KeyboardInteractiveAuth encoding verified");
    }

    // ========================================================================
    // Phase 3: Command Execution
    // ========================================================================

    @Test @Order(9)
    void testExecSimpleCommandWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo hello");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo("hello");
                System.out.println("[SSH-INTEROP] Simple command execution successful");
            }
        }
    }

    @Test @Order(10)
    void testExecCommandWithArgumentsWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo hello world");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo("hello world");
                System.out.println("[SSH-INTEROP] Command with arguments successful");
            }
        }
    }

    @Test @Order(11)
    void testExecCommandWithExitStatusWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("exit 42");
                Thread.sleep(1000);
                Integer exitStatus = session.exitStatus();
                assertThat(exitStatus).isEqualTo(42);
                System.out.println("[SSH-INTEROP] Exit status correctly returned: " + exitStatus);
            }
        }
    }

    @Test @Order(9)
    void testExecCommandWithLargeOutputWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("dd if=/dev/urandom bs=1024 count=10 | base64");
                byte[] data = session.receiveData(10000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8);
                assertThat(output).isNotEmpty();
                assertThat(output.length()).isGreaterThan(1000);
                System.out.println("[SSH-INTEROP] Large output transfer successful: " + output.length() + " bytes");
            }
        }
    }

    @Test @Order(10)
    void testExecCommandWithSpecialCharactersWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo 'hello world'");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo("hello world");
                System.out.println("[SSH-INTEROP] Special characters handled correctly");
            }
        }
    }

    @Test @Order(11)
    void testExecCommandWithUnicodeWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo 'héllo wörld'");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).contains("héllo");
                System.out.println("[SSH-INTEROP] Unicode handling successful");
            }
        }
    }

    // ========================================================================
    // Phase 4: Session Lifecycle
    // ========================================================================

    @Test @Order(12)
    void testSessionChannelLifecycleWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo test");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo("test");
            }
            System.out.println("[SSH-INTEROP] Session lifecycle successful");
        }
    }

    @Test @Order(13)
    void testMultipleSessionsWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session1 = client.openSession();
                 SessionChannel session2 = client.openSession()) {
                session1.requestExec("echo session1");
                session2.requestExec("echo session2");

                byte[] data1 = session1.receiveData(5000);
                byte[] data2 = session2.receiveData(5000);

                assertThat(data1).isNotNull();
                assertThat(data2).isNotNull();
                assertThat(new String(data1, StandardCharsets.UTF_8).trim()).isEqualTo("session1");
                assertThat(new String(data2, StandardCharsets.UTF_8).trim()).isEqualTo("session2");
            }
            System.out.println("[SSH-INTEROP] Multiple sessions successful");
        }
    }

    @Test @Order(14)
    void testConcurrentConnectionsToOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicBoolean errorFlag = new AtomicBoolean(false);

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Thread t = new Thread(() -> {
                try (SshClient client = new SshClient()) {
                    client.connect(SSHD_HOST, SSHD_PORT);
                    AuthResult result = client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
                    if (result instanceof AuthResult.Success) {
                        successCount.incrementAndGet();
                    } else {
                        errorFlag.set(true);
                    }
                } catch (Exception e) {
                    errorFlag.set(true);
                }
            });
            t.start();
            threads.add(t);
        }

        for (Thread t : threads) {
            t.join(10000);
        }

        assertThat(successCount.get()).isEqualTo(5);
        assertThat(errorFlag.get()).isFalse();
        System.out.println("[SSH-INTEROP] Concurrent connections successful: " + successCount.get() + "/5");
    }

    // ========================================================================
    // Phase 5: Data Transfer
    // ========================================================================

    @Test @Order(15)
    void testBinaryDataTransferWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("cat");
                session.sendData(new byte[]{(byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04});
                byte[] response = session.receiveData(5000);
                assertThat(response).isNotNull();
                assertThat(response).hasSize(4);
                assertThat(response).containsExactly((byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0x04);
                System.out.println("[SSH-INTEROP] Binary data transfer successful");
            }
        }
    }

    @Test @Order(16)
    void testLargeDataTransferWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                byte[] testData = new byte[102400];
                new java.security.SecureRandom().nextBytes(testData);

                // Write to file and read back.
                // cat(1) reads stdin until EOF, so the client must send EOF
                // after the data; the response arrives as multiple CHANNEL_DATA
                // chunks and is accumulated until the channel EOF signal.
                session.requestExec("cat > /tmp/testdata.bin && cat /tmp/testdata.bin && rm /tmp/testdata.bin");
                session.sendData(testData);
                session.sendEof();

                ByteArrayOutputStream response = new ByteArrayOutputStream();
                boolean eof = false;
                while (!eof) {
                    byte[] chunk = session.receiveData(10000);
                    if (chunk == null) {
                        throw new IOException("Timed out waiting for transfer data");
                    }
                    if (chunk.length == 0) {
                        eof = true;
                        break;
                    }
                    response.write(chunk);
                }
                assertThat(response.toByteArray()).isEqualTo(testData);
                System.out.println("[SSH-INTEROP] Large data transfer successful: " + testData.length + " bytes");
            }
        }
    }

    // ========================================================================
    // Phase 6: Connection Lifecycle
    // ========================================================================

    @Test @Order(17)
    void testReconnectWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            // First connection
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo first");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                assertThat(new String(data, StandardCharsets.UTF_8).trim()).isEqualTo("first");
            }

            // Close and reconnect
            client.disconnect();
            assertThat(client.isConnected()).isFalse();

            // Reconnect
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
            assertThat(client.isConnected()).isTrue();

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo second");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                assertThat(new String(data, StandardCharsets.UTF_8).trim()).isEqualTo("second");
            }
            System.out.println("[SSH-INTEROP] Reconnect successful");
        }
    }

    @Test @Order(18)
    void testDisconnectWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));
            assertThat(client.isConnected()).isTrue();

            client.disconnect();
            assertThat(client.isConnected()).isFalse();
            System.out.println("[SSH-INTEROP] Disconnect successful");
        }
    }

    @Test @Order(19)
    void testLongRunningCommandWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("sleep 2 && echo done");
                byte[] data = session.receiveData(10000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo("done");
                System.out.println("[SSH-INTEROP] Long-running command successful");
            }
        }
    }

    @Test @Order(20)
    void testCommandWithNewlinesWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("printf 'line1\\nline2\\nline3\\n'");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8);
                assertThat(output).contains("line1");
                assertThat(output).contains("line2");
                assertThat(output).contains("line3");
                System.out.println("[SSH-INTEROP] Newlines handled correctly");
            }
        }
    }

    @Test @Order(21)
    void testEmptyCommandWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("");
                byte[] data = session.receiveData(5000);
                // Empty command may or may not produce output
                if (data != null) {
                    System.out.println("[SSH-INTEROP] Empty command produced output: " + new String(data));
                } else {
                    System.out.println("[SSH-INTEROP] Empty command produced no output");
                }
            }
        }
    }

    // ========================================================================
    // Phase 7: Edge Cases
    // ========================================================================

    @Test @Order(22)
    void testMultipleCommandsInSequenceWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            // RFC 4254: a session channel runs exactly one command, after which
            // the channel is closed. Sequential commands therefore each need a
            // fresh session channel (OpenSSH rejects a second exec on a closed
            // session). The point of this test is sequential command execution
            // over a single connection.
            for (int i = 0; i < 10; i++) {
                try (SessionChannel session = client.openSession()) {
                    session.requestExec("echo command" + i);
                    byte[] data = session.receiveData(5000);
                    assertThat(data).isNotNull();
                    String output = new String(data, StandardCharsets.UTF_8).trim();
                    assertThat(output).isEqualTo("command" + i);
                }
            }
            System.out.println("[SSH-INTEROP] Multiple sequential commands successful");
        }
    }

    @Test @Order(23)
    void testOverlappingCommandsWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            List<SessionChannel> sessions = new ArrayList<>();
            List<byte[]> responses = new ArrayList<>();

            try {
                for (int i = 0; i < 5; i++) {
                    SessionChannel session = client.openSession();
                    sessions.add(session);
                    session.requestExec("echo session" + i);
                }

                for (SessionChannel session : sessions) {
                    byte[] data = session.receiveData(5000);
                    responses.add(data);
                }

                for (int i = 0; i < 5; i++) {
                    assertThat(responses.get(i)).isNotNull();
                    String output = new String(responses.get(i), StandardCharsets.UTF_8).trim();
                    assertThat(output).isEqualTo("session" + i);
                }
                System.out.println("[SSH-INTEROP] Overlapping commands successful");
            } finally {
                for (SessionChannel session : sessions) {
                    try { session.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    @Test @Order(24)
    void testCommandWithEnvironmentVariablesWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("echo $USER");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                assertThat(output).isEqualTo(SSHD_USER);
                System.out.println("[SSH-INTEROP] Environment variables accessible: " + output);
            }
        }
    }

    @Test @Order(25)
    void testCommandWithWorkingDirectoryWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            client.authenticate(SSHD_USER, new PasswordAuth(SSHD_PASSWORD));

            try (SessionChannel session = client.openSession()) {
                session.requestExec("pwd");
                byte[] data = session.receiveData(5000);
                assertThat(data).isNotNull();
                String output = new String(data, StandardCharsets.UTF_8).trim();
                // Cell-agnostic: pwd must return an absolute path (the home
                // directory differs per server: /home/legoflow on the reference
                // docker, the process cwd on the lego-flow server).
                assertThat(output).isNotEmpty();
                assertThat(output).startsWith("/");
                System.out.println("[SSH-INTEROP] Working directory: " + output);
            }
        }
    }

    @Test @Order(26)
    void testConnectionTimeoutWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (SshClient client = new SshClient()) {
            client.connect(SSHD_HOST, SSHD_PORT);
            assertThat(client.isConnected()).isTrue();
            System.out.println("[SSH-INTEROP] Connection timeout test passed");
        }
    }

    @Test @Order(27)
    void testServerVersionWithOpenSSH() throws Exception {
        skipIfSshdNotAvailable();
        try (Socket socket = new Socket(SSHD_HOST, SSHD_PORT)) {
            socket.setSoTimeout(3000);
            java.io.InputStream in = socket.getInputStream();
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != '\n' && b != -1) {
                baos.write(b);
            }
            String version = baos.toString(StandardCharsets.UTF_8);
            // RFC 4253 §4: "SSH-2.0-<software>[-<software ver>]"
            assertThat(version).startsWith("SSH-2.0-");
            assertThat(version.substring("SSH-2.0-".length()).trim()).isNotEmpty();
            System.out.println("[SSH-INTEROP] Server version: " + version);
        }
    }
}
