package ssg.legoflow.interop.ssh;

import org.junit.jupiter.api.*;
import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.hostkey.HostKeyAlgorithm;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.ssh.server.SshServerConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * SSH interop CI cell 2/4: the OpenSSH <b>CLI client</b> (runner-local
 * {@code ssh} binary) against the in-process Lego Flow SSH <b>server</b>.
 *
 * <p>Runs without Docker — the lego-flow server binds to an ephemeral
 * port (port 0) inside the test JVM. Public-key authentication is
 * exercised with a freshly generated ed25519 key (password auth is not
 * testable non-interactively from the CLI). Skipped when the runner
 * has no {@code ssh}/{@code ssh-keygen} on PATH (e.g. Windows).
 *
 * <p>Part of the {@code interop-ssh} group (see
 * {@code interop-tests/doc/ci-groups.md}).
 *
 * <p><b>Reference:</b> OpenSSH (https://www.openssh.com/), RFC 4251–4256.
 */
@Tag("interop-ssh")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(60)
class SshOpenSshCliLegoServerTest {

    private static final String USER = "legoflow";
    private static final String PASSWORD = "legoflow";

    private SshServer legoServer;
    private int port;
    private Path keyDir;
    private Path privateKey;

    @BeforeAll
    static void requireSshCli() {
        assumeTrue(isCommandAvailable("ssh") && isCommandAvailable("ssh-keygen"),
                "OpenSSH client (ssh / ssh-keygen) not available on this host — "
                        + "this cell is skipped (CI runners provide openssh-client)");
    }

    @BeforeAll
    void startLegoServerAndGenerateKey() throws Exception {
        legoServer = new SshServer(SshServerConfig.builder().port(0).build());
        legoServer.setHostKey(SshKeyPair.generate(HostKeyAlgorithm.create("ssh-ed25519")));
        AuthContext auth = new AuthContext();
        auth.setPasswordValidator((u, p) -> USER.equals(u) && PASSWORD.equals(p));
        auth.setPublicKeyValidator((u, blob) -> USER.equals(u));
        legoServer.setAuthenticator(auth);
        // "exit <n>" returns n so the exit-status propagation is testable end-to-end
        legoServer.setCommandFactory((cmd, out, err) -> {
            try {
                out.write(("RAN:" + cmd + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (cmd.startsWith("exit ")) {
                    return Integer.parseInt(cmd.substring(5).trim());
                }
                return 0;
            } catch (Exception e) {
                return 1;
            }
        });
        legoServer.bind();
        port = legoServer.port();
        System.out.println("[SSH-INTEROP] lego-flow server ready on port " + port);

        keyDir = Files.createTempDirectory("ssh-cli-interop");
        privateKey = keyDir.resolve("id_ed25519");
        ExecResult keygen = runProcess("ssh-keygen",
                "-t", "ed25519", "-N", "", "-f", privateKey.toString(),
                "-C", "lego-interop", "-q");
        assertThat(keygen.exitCode())
                .as("ssh-keygen must succeed (output: %s)", keygen.output())
                .isEqualTo(0);
    }

    @AfterAll
    void stopLegoServerAndCleanKey() throws Exception {
        if (legoServer != null) {
            legoServer.close();
        }
        if (keyDir != null) {
            Files.deleteIfExists(privateKey);
            Files.deleteIfExists(privateKey.resolveSibling("id_ed25519.pub"));
            Files.deleteIfExists(keyDir);
        }
    }

    @Test
    void testPublicKeyAuthentication() throws Exception {
        ExecResult result = runSsh("echo PONG");
        assertThat(result.exitCode())
                .as("OpenSSH CLI public-key auth against lego-flow server (output: %s)",
                        result.output())
                .isEqualTo(0);
        assertThat(result.output()).contains("RAN:echo PONG");
    }

    @Test
    void testExecOutput() throws Exception {
        ExecResult result = runSsh("printf 'line1\\nline2\\n'");
        assertThat(result.exitCode()).isEqualTo(0);
        assertThat(result.output()).contains("line1");
        assertThat(result.output()).contains("line2");
    }

    @Test
    void testExitStatusPropagation() throws Exception {
        ExecResult result = runSsh("exit 7");
        assertThat(result.exitCode())
                .as("lego-flow server must propagate the exec exit status to the OpenSSH CLI")
                .isEqualTo(7);
        assertThat(result.output()).contains("RAN:exit 7");
    }

    @Test
    void testReconnect() throws Exception {
        assertThat(runSsh("echo first").output()).contains("RAN:echo first");
        assertThat(runSsh("echo second").output()).contains("RAN:echo second");
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private ExecResult runSsh(String command) throws Exception {
        return runProcess("ssh",
                "-i", privateKey.toString(),
                "-p", Integer.toString(port),
                "-o", "BatchMode=yes",
                "-o", "NumberOfPasswordPrompts=0",
                "-o", "StrictHostKeyChecking=no",
                "-o", "UserKnownHostsFile=/dev/null",
                "-o", "ConnectTimeout=10",
                USER + "@127.0.0.1",
                command);
    }

    private static ExecResult runProcess(String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IllegalStateException("Process timed out: " + String.join(" ", command));
        }
        return new ExecResult(process.exitValue(), output);
    }

    /**
     * Checks PATH for the binary via {@code which}/{@code where} — the tools
     * themselves have no reliable no-arg version flag ({@code ssh-keygen -V}
     * exits non-zero).
     */
    private static boolean isCommandAvailable(String name) {
        String os = System.getProperty("os.name", "").toLowerCase();
        String which = os.contains("win") ? "where" : "which";
        try {
            Process process = new ProcessBuilder(which, name)
                    .redirectErrorStream(true)
                    .start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                    && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private record ExecResult(int exitCode, String output) {}
}
