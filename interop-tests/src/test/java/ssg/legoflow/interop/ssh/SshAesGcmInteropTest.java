package ssg.legoflow.interop.ssh;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.cipher.BuiltinCiphers;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate test: forces the MINA client to negotiate <b>aes128-gcm@openssh.com</b>
 * against OpenSSH sshd, proving that aes128-gcm interop works end-to-end.
 *
 * <p><b>Scope: local-only periodic verification — NOT part of CI.</b> Skipped
 * (assumption) when no OpenSSH sshd is reachable on interop.sshd.port
 * (default 2222). The AES-GCM nonce construction is frozen in
 * {@code network/ssh/FINDINGS.md} (FREEZE registry).
 */
@Tag("interop-local-only")
class SshAesGcmInteropTest {

    private static final String SSHD_HOST = System.getProperty("interop.sshd.host", "localhost");
    private static final int SSHD_PORT = Integer.parseInt(System.getProperty("interop.sshd.port", "2222"));
    private static final String SSHD_USER = System.getProperty("interop.sshd.user", "legoflow");
    private static final String SSHD_PASSWORD = System.getProperty("interop.sshd.password", "legoflow");

    // Skip (assumption) when no OpenSSH sshd is reachable — local-only test
    private static boolean sshdAvailable = false;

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
        } catch (IOException e) {
            sshdAvailable = false;
        }
    }

    @BeforeEach
    void setUp() {
        org.junit.jupiter.api.Assumptions.assumeTrue(sshdAvailable,
                "OpenSSH server not available at " + SSHD_HOST + ":" + SSHD_PORT
                        + " (local-only periodic test — start the Docker sshd to run it)");
        sshClient = SshClient.setUpDefaultClient();
        sshClient.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        // Force aes128-gcm@openssh.com — the only cipher the client offers,
        // so a successful session proves aes128-gcm interop in both directions.
        sshClient.setCipherFactories(List.of(BuiltinCiphers.aes128gcm));
        sshClient.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sshClient != null) {
            sshClient.stop();
        }
    }

    @Test
    void testAesGcmSessionWithExec() throws Exception {
        try (ClientSession session = sshClient.connect(SSHD_USER, SSHD_HOST, SSHD_PORT)
                .verify(10, TimeUnit.SECONDS).getSession()) {
            session.addPasswordIdentity(SSHD_PASSWORD);
            session.auth().verify(10, TimeUnit.SECONDS);
            assertThat(session.isAuthenticated()).isTrue();

            try (var channel = session.createExecChannel("echo gcm-ok")) {
                channel.open().verify(10, TimeUnit.SECONDS);
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 10000);
                var out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = channel.getInvertedOut().read(buf)) != -1) out.write(buf, 0, n);
                assertThat(out.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("gcm-ok");
            }
        }
    }
}
