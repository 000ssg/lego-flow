package ssg.legoflow.ssh.scp;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.SshServer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.assertj.core.api.Assertions.*;

/**
 * End-to-end {@link ScpClient} over a self-started loopback {@link SshServer}:
 * the server's exec dispatch turns {@code scp -t/-f} commands into
 * {@link ScpServer} sink/source handlers, so these tests exercise the whole
 * client state machine (header, ACKs, content, trailing NUL, T commands)
 * against the real SCP protocol exchange.
 */
@Timeout(60)
class ScpClientE2ETest {

    private static final String USER = "scpuser";
    private static final String PASS = "scppass123";

    private static SshServer server;
    private static int port;

    @TempDir
    static Path serverRoot;

    @TempDir
    Path clientDir;

    @BeforeAll
    static void startServer() throws Exception {
        server = new SshServer();
        server.setHostKey(SshKeyPair.generate(new Ed25519()));
        var auth = new AuthContext();
        auth.setPasswordValidator((u, p) -> USER.equals(u) && PASS.equals(p));
        server.setAuthenticator(auth);
        server.setRootDirectory(serverRoot);
        server.bind(0);
        port = server.port();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) server.close();
    }

    private SshClient newClient() throws Exception {
        var client = new SshClient();
        client.connect("localhost", port);
        AuthResult r = client.authenticate(USER, new PasswordAuth(PASS));
        assertThat(r).isInstanceOf(AuthResult.Success.class);
        return client;
    }

    @Test
    void uploadRoundTripsFileContent() throws Exception {
        Path local = clientDir.resolve("upload.txt");
        byte[] content = "scp upload content\nline2\n".getBytes(StandardCharsets.UTF_8);
        Files.write(local, content);

        Path dest = serverRoot.resolve("uploads");
        Files.createDirectories(dest);

        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            scp.upload(local, "uploads");

            Path written = serverRoot.resolve("uploads").resolve("upload.txt");
            assertThat(Files.exists(written)).isTrue();
            assertThat(Files.readAllBytes(written)).isEqualTo(content);
            session.close();
        }
    }

    @Test
    void downloadRoundTripsFileContent() throws Exception {
        Path remote = serverRoot.resolve("downloads");
        Files.createDirectories(remote);
        byte[] content = "scp download content".getBytes(StandardCharsets.UTF_8);
        Files.write(remote.resolve("serverfile.bin"), content);

        Path local = clientDir.resolve("downloaded.bin");
        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            scp.download("downloads/serverfile.bin", local);

            assertThat(Files.exists(local)).isTrue();
            assertThat(Files.readAllBytes(local)).isEqualTo(content);
            session.close();
        }
    }

    @Test
    void downloadWithPreserveTimestampFlagStillDeliversContent() throws Exception {
        Path remote = serverRoot.resolve("ts");
        Files.createDirectories(remote);
        byte[] content = "timestamped file".getBytes(StandardCharsets.UTF_8);
        Path file = remote.resolve("ts.txt");
        Files.write(file, content);

        Path local = clientDir.resolve("ts-out.txt");
        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            scp.download("ts/ts.txt", local, true);
            assertThat(Files.readAllBytes(local)).isEqualTo(content);
            session.close();
        }
    }

    @Test
    void downloadMissingFileFailsWithScpError() throws Exception {
        Path local = clientDir.resolve("nope.bin");
        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            assertThatThrownBy(() -> scp.download("does-not-exist.bin", local))
                    .isInstanceOf(Exception.class)
                    .hasMessageContaining("SCP error");
            session.close();
        }
    }

    @Test
    void uploadDirectoryTransfersEachRegularFile() throws Exception {
        Path localDir = clientDir.resolve("mydir");
        Files.createDirectories(localDir);
        Files.writeString(localDir.resolve("a.txt"), "A");
        Files.writeString(localDir.resolve("b.txt"), "BB");
        Files.createDirectories(localDir.resolve("skip-me")); // non-regular entry

        Path dest = serverRoot.resolve("dir-uploads");
        Files.createDirectories(dest);

        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            scp.uploadDirectory(localDir, "dir-uploads");

            assertThat(Files.readString(serverRoot.resolve("dir-uploads/mydir/a.txt"))).isEqualTo("A");
            assertThat(Files.readString(serverRoot.resolve("dir-uploads/mydir/b.txt"))).isEqualTo("BB");
            session.close();
        }
    }

    @Test
    void uploadRejectsNonDirectory() throws Exception {
        Path file = clientDir.resolve("notadir");
        Files.writeString(file, "x");
        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            assertThatThrownBy(() -> scp.uploadDirectory(file, "somewhere"))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("Not a directory");
            session.close();
        }
    }

    @Test
    void uploadWithPreserveTimestampsSendsTCommand() throws Exception {
        Path local = clientDir.resolve("tsup.txt");
        Files.writeString(local, "ts upload");
        long mtimeSeconds = 1_700_000_000L;
        Files.setLastModifiedTime(local, FileTime.fromMillis(mtimeSeconds * 1000));

        Path dest = serverRoot.resolve("ts-up");
        Files.createDirectories(dest);

        try (var client = newClient()) {
            SessionChannel session = client.openSession();
            var scp = new ScpClient(session);
            scp.upload(local, "ts-up", true);

            Path written = serverRoot.resolve("ts-up/tsup.txt");
            assertThat(Files.readString(written)).isEqualTo("ts upload");
            long applied = Files.getLastModifiedTime(written).toMillis() / 1000;
            assertThat(applied).isEqualTo(mtimeSeconds);
            session.close();
        }
    }
}
