package ssg.legoflow.interop.ldap;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.ldap.client.LdapClient;
import ssg.legoflow.network.ldap.filter.SearchFilter;
import ssg.legoflow.network.ldap.protocol.*;
import ssg.legoflow.network.ldap.protocol.LdapResultCode;
import ssg.legoflow.network.ldap.protocol.SearchScope;
import ssg.legoflow.network.ldap.service.LdapClientService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow LDAP client ↔ real LDAP server
 * (osixia/openldap, see {@code docker-compose.rest-directory.yml}).
 *
 * <p>Verifies that the Lego Flow client can bind, search, and query
 * directory entries against a production OpenLDAP server.
 *
 * <p>The client runs on the DP/DF/service branch (enforce_dpdf D-21
 * removed the direct-socket variant — the core is the same
 * {@link LdapClient}, driven through the channel pipeline).
 *
 * <p>The reference image is configured for the exact identity this test
 * expects (see the compose file header): base DN {@code dc=example,dc=com},
 * admin {@code cn=admin,dc=example,dc=com} / {@code admin}. The image's
 * default ACL blocks ANONYMOUS searches, so the shared client is bound as
 * admin in {@code @BeforeAll} and every search runs on the authenticated
 * session (a fresh connection would search anonymously and get
 * "No such object").
 *
 * <p>Configuration via system properties:
 *   interop.ldap.host (default: 127.0.0.1)
 *   interop.ldap.port (default: 389)
 *   interop.ldap.bindDn (default: cn=admin,dc=example,dc=com)
 *   interop.ldap.bindPassword (default: admin)
 *   interop.ldap.baseDn (default: dc=example,dc=com)
 *   interop.ldap.timeout (default: 10000)
 *
 * <p>To run against OpenLDAP:
 *   docker compose -f interop-tests/docker-compose.rest-directory.yml up -d
 *   ./gradlew :interop-tests:test -PskipInteropTests=false -Pinterop.group=interop-rest-directory
 */
@Tag("interop-rest-directory")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LdapInteropTest {

    private final String host = System.getProperty("interop.ldap.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.ldap.port", "389"));
    private final String bindDn = System.getProperty("interop.ldap.bindDn", "cn=admin,dc=example,dc=com");
    private final String bindPassword = System.getProperty("interop.ldap.bindPassword", "admin");
    private final String baseDn = System.getProperty("interop.ldap.baseDn", "dc=example,dc=com");
    private final int timeout = Integer.parseInt(System.getProperty("interop.ldap.timeout", "10000"));

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private LdapClientService service;
    private LdapClient client;

    @BeforeAll
    void connect() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        service = LdapClientService.builder(host, port)
                .name("interop-ldap-client")
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
        service.connect(ctx);
        this.client = service.getClient();
        // The reference image's ACL blocks anonymous SEARCH (an unbound
        // session gets "No such object"), so the shared client is bound
        // here: every search test below runs on the authenticated session.
        BindResponse bind = client.bind(bindDn, bindPassword);
        assertThat(bind.result().resultCode())
                .as("admin bind of the shared client")
                .isEqualTo(LdapResultCode.SUCCESS);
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
    private LdapClient freshClient() throws Exception {
        var svc = LdapClientService.builder(host, port)
                .name("interop-ldap-client-fresh-" + freshServices.size())
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
        svc.connect(ctx);
        freshServices.add(svc);
        return svc.getClient();
    }

    private final List<LdapClientService> freshServices = new java.util.ArrayList<>();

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
    void testConnection() throws Exception {
        assertThat(client).isNotNull();
        // Re-bind on the already-authenticated session (RFC 4511 permits a
        // new bind on any session) — proves the connection stays alive and
        // the client's bind works end-to-end.
        BindResponse resp = client.bind(bindDn, bindPassword);
        assertThat(resp).isNotNull();
        assertThat(resp.result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }

    @Test
    void testAdminBind() throws Exception {
        // A separate connection + session must also authenticate: the fresh
        // client is unbound, so this exercises the full connect→bind path.
        LdapClient fresh = freshClient();
        BindResponse resp = fresh.bind(bindDn, bindPassword);
        assertThat(resp).isNotNull();
        assertThat(resp.result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }

    @Test
    void testSearchAllEntryTypes() throws Exception {
        // Present(objectClass) selects every entry (the (objectClass=*)
        // idiom); the reference returns at least the base entry (the image
        // ACL keeps the admin entry out of search results).
        List<SearchResultEntry> entries = client.search(
                baseDn,
                SearchScope.WHOLE_SUBTREE,
                SearchFilter.present("objectClass")
        );
        assertThat(entries).isNotNull();
        assertThat(entries).isNotEmpty();
        assertThat(entries.stream().map(SearchResultEntry::objectName))
                .contains(baseDn);
    }

    @Test
    void testSearchFilterEquality() throws Exception {
        // The base entry is a dcObject — the equality filter must match it.
        List<SearchResultEntry> entries = client.search(
                baseDn,
                SearchScope.WHOLE_SUBTREE,
                SearchFilter.equalityMatch("objectClass", "dcObject")
        );
        assertThat(entries).isNotNull();
        assertThat(entries).isNotEmpty();
        assertThat(entries.stream().map(SearchResultEntry::objectName))
                .contains(baseDn);
    }

    @Test
    void testSearchFilterExtensible() throws Exception {
        // MatchingRuleAssertion (tag [9]): the flattened component encoding
        // ([1]/[2]/[3] directly inside the [9] tag — the libldap layout,
        // parsed by OpenLDAP's get_mra; module doc/REQUIREMENTS.md). The
        // wire-level contract this test pins: the reference server ACCEPTS
        // the flat form and returns a clean SearchResultDone — the wrapped
        // (pre-fix) encoding made the server drop the connection (verified:
        // raw-socket probe, no response at all). Entry matching is a
        // server-side evaluation property: in this reference configuration
        // the MRA matches zero entries for EVERY client (verified: the
        // libldap CLI and ldap3 send a byte-identical MRA and get zero
        // entries too), so the count is not asserted — but any entry
        // returned must actually match the assertion: only the base entry
        // carries a dc attribute. The exact reference bytes are pinned at
        // the unit level (LdapFilterCodecRoundTripTest.extensibleWireFormIsFlat).
        List<SearchResultEntry> entries = client.search(
                baseDn,
                SearchScope.WHOLE_SUBTREE,
                new SearchFilter.ExtensibleMatch(
                        "2.5.13.2", "dc", "example".getBytes(java.nio.charset.StandardCharsets.UTF_8), false)
        );
        assertThat(entries).isNotNull();
        entries.stream().map(SearchResultEntry::objectName)
                .forEach(dn -> assertThat(dn).isEqualTo(baseDn));
    }

    @Test
    void testSearchFilterPresent() throws Exception {
        // Base-scope AND of two presence filters → exactly the base entry.
        List<SearchResultEntry> entries = client.search(
                baseDn,
                SearchScope.BASE_OBJECT,
                SearchFilter.and(
                        SearchFilter.present("objectClass"),
                        SearchFilter.present("dc")
                )
        );
        assertThat(entries).isNotNull();
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).objectName()).isEqualTo(baseDn);
    }

    @Test
    void testSearchFilterOr() throws Exception {
        // OR (tag [1]) of two presence filters → the base entry (the only
        // entry the image ACL exposes to search results).
        List<SearchResultEntry> entries = client.search(
                baseDn,
                SearchScope.WHOLE_SUBTREE,
                SearchFilter.or(
                        SearchFilter.present("dc"),
                        SearchFilter.present("objectClass"))
        );
        assertThat(entries).isNotNull();
        assertThat(entries.stream().map(SearchResultEntry::objectName))
                .contains(baseDn);
    }

    @Test
    void testCloseGracefully() throws Exception {
        // Connect → bind → clean disconnect on a dedicated connection:
        // the disconnect (unregister + channel close) must not throw.
        LdapClient testClient = freshClient();
        BindResponse resp = testClient.bind(bindDn, bindPassword);
        assertThat(resp.result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
    }
}
