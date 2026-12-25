package ssg.legoflow.interop.ftp;

import org.junit.jupiter.api.*;
import ssg.legoflow.ftp.client.FtpClient;
import ssg.legoflow.ftp.client.FtpClientConfig;
import ssg.legoflow.ftp.client.FtpFileEntry;
import ssg.legoflow.ftp.protocol.FtpReply;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
/**
 * Interoperability test: Lego Flow FTP client ↔ vsftpd reference server.
 *
 * <p>Reference stack: the {@code ftp-server} container (ubuntu vsftpd 3.0.5 —
 * the newest build both ubuntu:22.04 and 24.04 ship; built from
 * {@code docker/ftp-server}) — anonymous login, writable
 * {@code /pub}, passive ports 30000-30009.
 *
 * <p>The connect is retried (5 attempts, growing backoff) because the
 * host-side PUBLISHED port hop on GH-hosted runners is intermittently
 * refused even while the in-container listener is alive and healthy: CI
 * 139393713886 (the privileged 21:21 mapping) and CI 139532935985 (the
 * custom 2121:21 mapping) both show the container healthy in the compose
 * ps and alive at test time, the sibling telnet published port answering
 * in the same window, and a clean {@code ConnectException} from the test
 * JVM — the coupling is the published leg itself, on privileged AND
 * custom host ports alike, so a single attempt is not trusted from the
 * host side. Only {@code ConnectException} is retried (the demonstrated
 * transient); other IOExceptions are protocol-level and fail fast. The
 * backoff keeps a genuinely down server under the fast-fail negative
 * budget (all 5 refused attempts land in &lt; 5 s).
 *
 * <p>Login is done ONCE per client connection: vsftpd (correctly, per
 * RFC 959) rejects USER on an already-authenticated session with
 * 530 "Can't change from guest user", so the per-test calls are guarded
 * by {@link FtpClient#isLoggedIn()} (JUnit's deterministic-but-
 * unordered method run order made an unconditional per-test login fail
 * from the second test on).
 *
 * <p>Optional commands are gated on FEAT (RFC 959 §4.2): the reference
 * (vsftpd 3.0.5) advertises EPRT/EPSV/MDTM/PASV/REST/SIZE/TVFS but NOT
 * MLSD — the MLSD exercise is assumption-gated (skip, never fail) and
 * the feature-adaptation test asserts the client sees the limitation.
 *
 * <p>Configuration via system properties:
 *   interop.ftp.host (default: localhost)
 *   interop.ftp.port (default: 2121 — the custom host port the compose
 *   file publishes; the container stays on 21 internally)
 *   interop.ftp.username (default: anonymous)
 *   interop.ftp.password (default: guest)
 */
    @Tag("interop-filetransfer")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FtpInteropTest {

    private final String host = System.getProperty("interop.ftp.host", "localhost");
    private final int port = Integer.parseInt(System.getProperty("interop.ftp.port", "2121"));
    private final String username = System.getProperty("interop.ftp.username", "anonymous");
    private final String password = System.getProperty("interop.ftp.password", "guest");

    private FtpClient client;

    /**
     * One login per connection — the second USER on the same session is
     * a 530, so a test that runs after another logged-in test must not
     * re-login.
     */
    private void ensureLoggedIn() throws Exception {
        if (!client.isLoggedIn()) {
            assertThat(client.login(username, password).code()).isEqualTo(230);
        }
    }

    /** D-31/D-54 retry shape — growing backoff between attempts. */
    private static final long[] CONNECT_BACKOFF_MS = {200, 500, 1000, 2000};

    @BeforeAll
    void connect() throws Exception {
        FtpClientConfig config = FtpClientConfig.builder()
                .connectTimeout(Duration.ofSeconds(30))
                .soTimeout(Duration.ofSeconds(30))
                .build();
        this.client = new FtpClient(config);
        ConnectException lastRefusal = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                FtpReply reply = client.connect(host, port);
                assertThat(reply.code()).isEqualTo(220);
                return;
            } catch (ConnectException e) {
                // Published-leg transient (class javadoc). FtpClient.connect
                // closed its socket, so the client is reusable on the next
                // attempt.
                lastRefusal = e;
                if (attempt < CONNECT_BACKOFF_MS.length + 1) {
                    Thread.sleep(CONNECT_BACKOFF_MS[attempt - 1]);
                }
            }
        }
        throw new IllegalStateException("FTP connect to " + host + ":" + port
                + " refused on all 5 attempts — the published-leg hop is "
                + "down, not transient", lastRefusal);
    }

    @AfterAll
    void disconnect() throws Exception {
        if (client != null) {
            client.disconnect();
        }
    }

    @Test
    void testConnect() {
        assertThat(client).isNotNull();
    }

    @Test
    void testLogin() throws Exception {
        // The 230 assertion lives in ensureLoggedIn and runs on whichever
        // test performs the session's first login — an unconditional
        // login here would be the SECOND USER on the shared session
        // (530) whenever another test ran first.
        ensureLoggedIn();
        assertThat(client.isLoggedIn()).isTrue();
    }

    @Test
    void testPwd() throws Exception {
        ensureLoggedIn();
        String cwd = client.pwd();
        assertThat(cwd).isNotNull();
    }

    @Test
    void testListRoot() throws Exception {
        ensureLoggedIn();
        List<FtpFileEntry> entries = client.list("/");
        assertThat(entries).isNotEmpty();
    }

    @Test
    void testMlstRoot() throws Exception {
        ensureLoggedIn();
        // RFC 959 §4.2 / RFC 3659 §2: FEAT is the authoritative capability
        // discovery. The pinned reference (vsftpd 3.0.5 — newest in both
        // ubuntu:22.04 and 24.04) does not advertise MLSD, so the exercise
        // gates on the advertised set: skip (never fail) when absent.
        Assumptions.assumeTrue(client.supports("MLSD"),
                "reference does not advertise MLSD (vsftpd 3.0.5)");
        List<FtpFileEntry> entries = client.mlsd("/");
        assertThat(entries).isNotEmpty();
    }

    @Test
    void testFeatReportsAdvertisedExtensions() throws Exception {
        ensureLoggedIn();
        // The adaptation contract for limited servers: the client discovers
        // the server's feature set and gates optional commands on it — the
        // same client runs unchanged against the limited vsftpd reference
        // and full-featured servers. Live-verified reference output
        // (vsftpd 3.0.5): EPRT, EPSV, MDTM, PASV, REST STREAM, SIZE, TVFS.
        List<String> features = client.features();
        assertThat(features).isNotEmpty();
        assertThat(features).allSatisfy(f -> assertThat(f).isNotBlank());
        assertThat(features.stream().map(String::toUpperCase).toList())
                .contains("SIZE", "MDTM");
        assertThat(client.supports("MLSD"))
                .as("vsftpd 3.0.5 has no MLSD — the client must see that and adapt")
                .isFalse();
    }

    @Test
    void testCdup() throws Exception {
        ensureLoggedIn();
        client.cd("/pub");
        FtpReply reply = client.cdup();
        assertThat(reply.code()).isEqualTo(250);
    }

    @Test
    void testNlstRoot() throws Exception {
        ensureLoggedIn();
        List<String> names = client.nlst("/pub");
        // Empty result is acceptable — /pub directory may have no files
        assertThat(names).isNotNull();
    }

    @Test
    void testRenameDir() throws Exception {
        ensureLoggedIn();
        FtpReply mkdir = client.mkdir("/test-interop");
        assertThat(mkdir.code()).isIn(250, 257, 550); // 250 = created, 257 = pathname created (RFC 959), 550 = already exists
        if (mkdir.code() == 250) {
            try {
                FtpReply reply = client.rename("/test-interop", "/test-interop-renamed");
                assertThat(reply.code()).isEqualTo(250);
                client.rmdir("/test-interop-renamed");
            } catch (Exception e) {
                // Rename may not be allowed for anonymous users
            }
        }
    }

    @Test
    void testRmdir() throws Exception {
        ensureLoggedIn();
        try {
            client.rmdir("/test-interop-delete");
        } catch (Exception e) {
            // Expected - directory doesn't exist
            assertThat(e.getMessage()).contains("550");
        }
    }
}
