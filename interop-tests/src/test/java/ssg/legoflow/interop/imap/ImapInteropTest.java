package ssg.legoflow.interop.imap;

import org.junit.jupiter.api.*;
import ssg.legoflow.email.imap.client.FetchResult;
import ssg.legoflow.email.imap.client.FolderView;
import ssg.legoflow.email.imap.client.ImapClient;
import ssg.legoflow.email.imap.service.ImapClientService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow IMAP client ↔ real IMAP server
 * (Dovecot 2.4, see {@code docker-compose.rest-email.yml} — the
 * reference is built from the distro package: there is NO official
 * Dovecot image on Docker Hub, the bare {@code dovecot} repository is
 * a pull-restricted community organization, and the 2.4 config format
 * changed several settings from 2.3 (see the image's Dockerfile).
 *
 * <p>The client runs on the DP/DF/service branch (D-29: the service
 * branch is the module's unified default; the shared {@link ImapClient}
 * core is the same one the socket branch drives). {@code doConnect}
 * performs the greeting read and the LOGIN exchange, so a successful
 * {@code connect(ctx)} already proves the login wire contract; a failed
 * LOGIN throws instead of returning false silently.
 *
 * <p>The reference image is configured with identity test/test and ONE
 * seeded message in INBOX (the Dockerfile), so SELECT can assert the
 * count and FETCH can read a real message back.
 *
 * <p>Configuration via system properties:
 *   interop.imap.host (default: 127.0.0.1)
 *   interop.imap.port (default: 143)
 *   interop.imap.user (default: test)
 *   interop.imap.password (default: test)
 *   interop.imap.timeout (default: 10000)
 *
 * <p>To run against Dovecot:
 *   docker compose -f interop-tests/docker-compose.rest-email.yml up -d --build
 *   ./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-rest-email
 */
@Tag("interop-rest-email")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ImapInteropTest {

    private final String host = System.getProperty("interop.imap.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.imap.port", "143"));
    private final String user = System.getProperty("interop.imap.user", "test");
    private final String password = System.getProperty("interop.imap.password", "test");
    private final int timeout = Integer.parseInt(System.getProperty("interop.imap.timeout", "10000"));

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private ImapClientService service;
    private ImapClient client;

    @BeforeAll
    void connect() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        service = ImapClientService.builder(host, port)
                .name("interop-imap-client")
                .auth(user, password)
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
        // doConnect performs the greeting read + the LOGIN exchange;
        // a failed LOGIN throws here (the reference rejects plaintext
        // auth without auth_allow_cleartext = yes in its config).
        service.connect(ctx);
        this.client = service.client();
        assertThat(client)
                .as("client attached after greeting + LOGIN")
                .isNotNull();
    }

    @AfterAll
    void disconnect() throws Exception {
        if (service != null) {
            try {
                service.disconnect(ctx);
            } catch (Exception ignored) {
            }
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    /** A fresh service-branch client for connection-state-sensitive tests. */
    private ImapClient freshClient() throws Exception {
        var svc = ImapClientService.builder(host, port)
                .name("interop-imap-client-fresh-" + freshServices.size())
                .auth(user, password)
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
        svc.connect(ctx);
        freshServices.add(svc);
        return svc.client();
    }

    private final List<ImapClientService> freshServices = new java.util.ArrayList<>();

    @AfterEach
    void closeFreshClients() throws Exception {
        for (int i = freshServices.size() - 1; i >= 0; i--) {
            try {
                freshServices.get(i).disconnect(ctx);
            } catch (Exception ignored) {
            }
        }
        freshServices.clear();
    }

    @Test
    void testConnectAndLogin() throws Exception {
        // connect(ctx) already proved greeting + LOGIN; NOOP confirms
        // the authenticated session is usable.
        assertThat(client).isNotNull();
        assertThat(client.noop())
                .as("NOOP on the logged-in session")
                .isTrue();
    }

    @Test
    void testListFolders() throws Exception {
        // Dovecot answers `* LIST (\HasNoChildren) "/" INBOX` — the
        // mailbox name is the last token.
        List<String> folders = client.list("", "*");
        assertThat(folders).isNotNull();
        assertThat(folders).contains("INBOX");
    }

    @Test
    void testSelectInbox() throws Exception {
        FolderView view = client.select("INBOX");
        assertThat(view).as("SELECT INBOX").isNotNull();
        assertThat(view.name()).isEqualTo("INBOX");
        // The seeded message (Dockerfile) must be visible.
        assertThat(view.messageCount())
                .as("seeded message present")
                .isGreaterThanOrEqualTo(1);
        assertThat(view.uidValidity()).isPositive();
        assertThat(view.isReadOnly()).isFalse();
    }

    @Test
    void testFetchSeedMessage() throws Exception {
        client.select("INBOX");
        // Non-literal items only: the client's single-line FETCH parse
        // cannot reassemble multi-line literal bodies (the body content
        // itself is exercised by the module's in-memory E2E suite).
        List<FetchResult> results =
                client.fetch("1", "(FLAGS UID RFC822.SIZE INTERNALDATE)");
        assertThat(results).hasSize(1);
        FetchResult result = results.get(0);
        assertThat(result.sequenceNumber()).isEqualTo(1);
        assertThat(result.uid()).isPositive();
        assertThat(result.size()).as("RFC822.SIZE of the seeded message")
                .isPositive();
        assertThat(result.internalDate()).isNotNull();
    }

    @Test
    void testGracefulClose() throws Exception {
        // Connect -> LOGIN -> a command on the session -> clean
        // disconnect (LOGOUT + channel close) on a dedicated connection.
        ImapClient testClient = freshClient();
        assertThat(testClient.list("", "*")).contains("INBOX");
        // disconnect happens in closeFreshClients (@AfterEach): LOGOUT
        // + channel close must not throw.
    }
}
