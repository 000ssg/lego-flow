package ssg.legoflow.interop.ssh;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.cipher.BuiltinCiphers;
import org.junit.jupiter.api.*;

import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate test: forces the MINA client to negotiate <b>aes128-gcm@openssh.com</b> against
 * OpenSSH sshd, proving that aes128-gcm interop works in this environment.
 *
 * <p>Also serves as the reference for the AES-GCM nonce construction that lego-flow
 * must match (see network/ssh/doc/plans/claude-fixes/WIP.md): 12-byte IV verbatim,
 * last 8 bytes = big-endian packet counter, first packet uses the raw IV, counter
 * incremented after each packet.
 *
 * <p>Prerequisite: OpenSSH sshd on interop.sshd.port (default 2222).
 */
@Tag("interop-rest")
class SshAesGcmInteropTest {

    private static final String SSHD_HOST = System.getProperty("interop.sshd.host", "localhost");
    private static final int SSHD_PORT = Integer.parseInt(System.getProperty("interop.sshd.port", "2222"));
    private static final String SSHD_USER = System.getProperty("interop.sshd.user", "legoflow");
    private static final String SSHD_PASSWORD = System.getProperty("interop.sshd.password", "legoflow");

    private SshClient sshClient;

    @BeforeEach
    void setUp() {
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
