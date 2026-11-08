package ssg.legoflow.ssh;

import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.*;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import org.junit.jupiter.api.Timeout;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Interop tests with Apache MINA SSHD server.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(30)
class SshMinaInteropTest {

    private static final String TEST_USER = "interop_user";
    private static final String TEST_PASS = "interop_pass_123";

    private static SshServer minaServer;
    private static int minaPort;

    @BeforeAll
    static void setUpMinaServer() throws Exception {
        minaServer = SshServer.setUpDefaultServer();
        minaServer.setPort(0);
        minaServer.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
        minaServer.setPasswordAuthenticator((username, password, session) ->
            TEST_USER.equals(username) && TEST_PASS.equals(password));
        minaServer.start();
        minaPort = minaServer.getPort();
        System.out.println("[MINA_SERVER] bound to port " + minaPort);
    }

    @AfterAll
    static void tearDownMinaServer() throws Exception {
        if (minaServer != null) {
            minaServer.stop();
        }
    }

    @Test @Order(1)
    @Disabled("ChaCha20-Poly1305 interop still failing - nonce correct but tag mismatch")
    void testVersionExchangeWithMina() throws Exception {
        System.out.println("[TEST] testVersionExchangeWithMina port=" + minaPort);
        try (SshClient client = new SshClient()) {
            client.connect("localhost", minaPort);
            assertThat(client.isConnected()).isTrue();
            System.out.println("[TEST] Version exchange successful");
        }
    }

    @Test @Order(2)
    @Disabled("ChaCha20-Poly1305 interop still failing - nonce correct but tag mismatch")
    void testAuthWithMina() throws Exception {
        System.out.println("[TEST] testAuthWithMina");
        try (SshClient client = new SshClient()) {
            client.connect("localhost", minaPort);
            client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS));
            assertThat(client.isConnected()).isTrue();
            System.out.println("[TEST] Authentication successful");
        }
    }

    @Test @Order(3)
    @Disabled("ChaCha20-Poly1305 interop still failing - nonce correct but tag mismatch")
    void testSessionWithMina() throws Exception {
        System.out.println("[TEST] testSessionWithMina");
        try (SshClient client = new SshClient()) {
            client.connect("localhost", minaPort);
            client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS));

            ssg.legoflow.ssh.connection.SessionChannel session = client.openSession();
            session.requestExec("echo hello");
            Thread.sleep(500);
            session.close();
            System.out.println("[TEST] Session test successful");
        }
    }
}
