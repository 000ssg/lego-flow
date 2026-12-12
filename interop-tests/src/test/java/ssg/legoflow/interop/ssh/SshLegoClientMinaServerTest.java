package ssg.legoflow.interop.ssh;

import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.SshClientConfig;
import ssg.legoflow.ssh.connection.SessionChannel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Security;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSH interop CI cell 3/4: Lego Flow SSH <b>client</b> against an
 * in-process Apache MINA SSHD <b>server</b>.
 *
 * <p>Runs without Docker — the MINA server binds to an ephemeral port
 * (port 0) inside the test JVM. Part of the {@code interop-ssh} group
 * (see {@code interop-tests/doc/ci-groups.md}).
 *
 * <p><b>Reference:</b> Apache MINA SSHD 2.14
 * (https://mina.apache.org/sshd-project/), RFC 4251–4256.
 */
@Tag("interop-ssh")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(60)
class SshLegoClientMinaServerTest {

    private static final String USER = "legoflow";
    private static final String PASSWORD = "legoflow";

    @TempDir
    Path hostKeyDir;

    private SshServer minaServer;
    private int port;

    @BeforeAll
    void startMinaServer() throws Exception {
        // MINA 2.14's generator host-key provider requires BouncyCastle
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
        minaServer = SshServer.setUpDefaultServer();
        minaServer.setPort(0);
        var hostKeys = SecurityUtils.createGeneratorHostKeyProvider(hostKeyDir);
        hostKeys.setAlgorithm("RSA");
        hostKeys.setKeySize(3072);
        minaServer.setKeyPairProvider(hostKeys);
        minaServer.setPasswordAuthenticator((u, p, s) -> USER.equals(u) && PASSWORD.equals(p));
        minaServer.setCommandFactory((channel, command) -> new EchoCommand(command));
        minaServer.start();
        port = minaServer.getPort();
        System.out.println("[SSH-INTEROP] MINA server ready on port " + port);
    }

    @AfterAll
    void stopMinaServer() throws Exception {
        if (minaServer != null) {
            minaServer.stop(true);
        }
    }

    @Test
    void testPasswordAuthentication() throws Exception {
        SshClientConfig config = SshClientConfig.builder().strictHostKeyChecking(false).build();
        try (SshClient client = new SshClient(config)) {
            client.connect("127.0.0.1", port);
            AuthResult result = client.authenticate(USER, new PasswordAuth(PASSWORD));
            assertThat(result)
                    .as("Lego client password auth against MINA server")
                    .isInstanceOf(AuthResult.Success.class);
        }
    }

    @Test
    void testExecCommand() throws Exception {
        String output = exec("echo PONG");
        assertThat(output)
                .as("MINA server must echo the command back to the lego client")
                .contains("RAN:echo PONG");
    }

    @Test
    void testSequentialSessions() throws Exception {
        assertThat(exec("echo first")).contains("RAN:echo first");
        assertThat(exec("echo second")).contains("RAN:echo second");
    }

    @Test
    void testCommandWithOutputData() throws Exception {
        String output = exec("printf 'line1\\nline2\\n'");
        assertThat(output).contains("line1");
        assertThat(output).contains("line2");
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private String exec(String command) throws Exception {
        SshClientConfig config = SshClientConfig.builder().strictHostKeyChecking(false).build();
        try (SshClient client = new SshClient(config)) {
            client.connect("127.0.0.1", port);
            AuthResult result = client.authenticate(USER, new PasswordAuth(PASSWORD));
            assertThat(result).isInstanceOf(AuthResult.Success.class);
            try (SessionChannel session = client.openSession()) {
                session.requestExec(command);
                StringBuilder sb = new StringBuilder();
                while (true) {
                    byte[] chunk = session.receiveData(5000);
                    if (chunk == null || chunk.length == 0) break;
                    sb.append(new String(chunk, StandardCharsets.UTF_8));
                    if (sb.length() > 65536) break;
                }
                return sb.toString();
            }
        }
    }

    /** Minimal MINA server command: writes "RAN:<command>" and exits 0. */
    private static final class EchoCommand implements Command {
        private final String command;
        private ExitCallback callback;
        private OutputStream out;

        EchoCommand(String command) {
            this.command = command;
        }

        @Override public void setExitCallback(ExitCallback callback) { this.callback = callback; }
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setInputStream(InputStream in) {}
        @Override public void setErrorStream(OutputStream err) {}

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            if (out != null) {
                out.write(("RAN:" + command + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (callback != null) callback.onExit(0);
        }

        @Override public void destroy(ChannelSession channel) {}
    }
}
