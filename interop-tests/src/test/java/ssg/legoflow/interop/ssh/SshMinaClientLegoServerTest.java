package ssg.legoflow.interop.ssh;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.junit.jupiter.api.*;
import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.hostkey.HostKeyAlgorithm;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.ssh.server.SshServerConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSH interop CI cell 4/4: Apache MINA SSHD <b>client</b> against the
 * in-process Lego Flow SSH <b>server</b>.
 *
 * <p>Runs without Docker — the lego-flow server binds to an ephemeral
 * port (port 0) inside the test JVM. Part of the {@code interop-ssh}
 * group (see {@code interop-tests/doc/ci-groups.md}).
 *
 * <p><b>Reference:</b> Apache MINA SSHD 2.14
 * (https://mina.apache.org/sshd-project/), RFC 4251–4256.
 */
@Tag("interop-ssh")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(60)
class SshMinaClientLegoServerTest {

    private static final String USER = "legoflow";
    private static final String PASSWORD = "legoflow";

    private SshServer legoServer;
    private int port;

    @BeforeAll
    void startLegoServer() throws Exception {
        legoServer = new SshServer(SshServerConfig.builder().port(0).build());
        legoServer.setHostKey(SshKeyPair.generate(HostKeyAlgorithm.create("rsa-sha2-512")));
        AuthContext auth = new AuthContext();
        auth.setPasswordValidator((u, p) -> USER.equals(u) && PASSWORD.equals(p));
        auth.setPublicKeyValidator((u, blob) -> USER.equals(u));
        legoServer.setAuthenticator(auth);
        legoServer.setCommandFactory((cmd, out, err) -> {
            try {
                out.write(("RAN:" + cmd + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                return 0;
            } catch (IOException e) {
                return 1;
            }
        });
        legoServer.bind();
        port = legoServer.port();
        System.out.println("[SSH-INTEROP] lego-flow server ready on port " + port);
    }

    @AfterAll
    void stopLegoServer() throws Exception {
        if (legoServer != null) {
            legoServer.close();
        }
    }

    @Test
    void testPasswordAuthentication() throws Exception {
        try (SshClient client = newMinaClient()) {
            try (ClientSession session = connect(client)) {
                assertThat(session.isAuthenticated())
                        .as("MINA client must authenticate against the lego-flow server")
                        .isTrue();
            }
        }
    }

    @Test
    void testExecCommand() throws Exception {
        String output = exec("echo PONG");
        assertThat(output)
                .as("lego-flow server must echo the command back to the MINA client")
                .contains("RAN:echo PONG");
    }

    @Test
    void testExecExitStatus() throws Exception {
        try (SshClient client = newMinaClient()) {
            try (ClientSession session = connect(client)) {
                try (ChannelExec channel = session.createExecChannel("echo PONG")) {
                    channel.open().verify(30, TimeUnit.SECONDS);
                    channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 30000);
                    assertThat(channel.getExitStatus())
                            .as("Exit status delivered over the lego-flow server")
                            .isEqualTo(0);
                }
            }
        }
    }

    @Test
    void testSequentialSessions() throws Exception {
        assertThat(exec("echo first")).contains("RAN:echo first");
        assertThat(exec("echo second")).contains("RAN:echo second");
    }

    @Test
    void testUnicodeCommand() throws Exception {
        String output = exec("echo 'Hello 世界'");
        assertThat(output).contains("Hello 世界");
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private SshClient newMinaClient() {
        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
        return client;
    }

    private ClientSession connect(SshClient client) throws Exception {
        ClientSession session = client.connect(USER, "127.0.0.1", port)
                .verify(30, TimeUnit.SECONDS)
                .getSession();
        session.addPasswordIdentity(PASSWORD);
        session.auth().verify(30, TimeUnit.SECONDS);
        return session;
    }

    private String exec(String command) throws Exception {
        try (SshClient client = newMinaClient()) {
            try (ClientSession session = connect(client)) {
                try (ChannelExec channel = session.createExecChannel(command)) {
                    channel.open().verify(30, TimeUnit.SECONDS);
                    channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 30000);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = channel.getInvertedOut().read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    return new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            }
        }
    }
}
