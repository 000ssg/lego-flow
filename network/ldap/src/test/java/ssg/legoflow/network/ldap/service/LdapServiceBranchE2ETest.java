package ssg.legoflow.network.ldap.service;

import ssg.legoflow.network.ldap.client.LdapClient;
import ssg.legoflow.network.ldap.filter.SearchFilter;
import ssg.legoflow.network.ldap.protocol.*;
import ssg.legoflow.network.ldap.server.InMemoryDirectoryBackend;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the LDAP service branch (enforce_dpdf Phase 5): the full
 * operation surface plus the negative-result cases, service client ↔
 * service server over loopback. This module is now service-branch-only
 * (D-21) — the protocol core ({@code LdapClient}/{@code
 * LdapRequestDispatcher}) is identical to what the removed socket
 * branch ran, so the cross-branch compatibility question no longer
 * exists; the wire format is pinned by the codec golden tests (L1) and
 * the in-memory pair (L2).
 *
 * <p>Lifecycle mirrors the syslog/ftp service-branch tests: one
 * manager-driven service per test, loopback only.
 */
@Timeout(90)
class LdapServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    /** Connected service pairs, torn down (reverse order) before the rig. */
    private final List<ServicePair> clientsToTearDown = new java.util.ArrayList<>();

    @BeforeEach
    void startRig() {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        for (int i = clientsToTearDown.size() - 1; i >= 0; i--) {
            var pair = clientsToTearDown.get(i);
            try {
                pair.service().disconnect(ctx);
            } catch (Exception ignored) {
            }
            try {
                pair.server().disconnect(ctx);
            } catch (Exception ignored) {
            }
        }
        clientsToTearDown.clear();
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    /** The same seed the pre-Phase-5 socket-branch integration tests used. */
    private static InMemoryDirectoryBackend seededBackend() {
        var backend = new InMemoryDirectoryBackend();
        backend.addEntry("dc=example,dc=com", List.of(
                LdapAttribute.of("objectClass", "top", "domain"),
                LdapAttribute.of("dc", "example")
        ));
        backend.addEntry("ou=People,dc=example,dc=com", List.of(
                LdapAttribute.of("objectClass", "top", "organizationalUnit"),
                LdapAttribute.of("ou", "People")
        ));
        backend.addEntry("cn=John Doe,ou=People,dc=example,dc=com", List.of(
                LdapAttribute.of("objectClass", "person", "inetOrgPerson"),
                LdapAttribute.of("cn", "John Doe"),
                LdapAttribute.of("sn", "Doe"),
                LdapAttribute.of("mail", "john@example.com"),
                LdapAttribute.of("uid", "jdoe")
        ));
        backend.addEntry("cn=Jane Smith,ou=People,dc=example,dc=com", List.of(
                LdapAttribute.of("objectClass", "person", "inetOrgPerson"),
                LdapAttribute.of("cn", "Jane Smith"),
                LdapAttribute.of("sn", "Smith"),
                LdapAttribute.of("mail", "jane@example.com"),
                LdapAttribute.of("uid", "jsmith")
        ));
        backend.setCredentials("cn=admin,dc=example,dc=com", "secret");
        return backend;
    }

    private LdapClient connectClient(InMemoryDirectoryBackend backend) throws Exception {
        var server = LdapService.builder("127.0.0.1", 0).backend(backend).build();
        server.connect(ctx);
        // D-38 30 s policy scale: doConnect is connect-only (no gated
        // reads inside it), so the connect detector rides the 30 s scale
        // (the 5 s builder default is below scale; run 132310500806).
        var service = LdapClientService.builder("127.0.0.1", server.localPort())
                .connectTimeout(30_000)
                .build();
        service.connect(ctx);
        // Wire the teardown back onto the server so every test cleans up.
        clientsToTearDown.add(new ServicePair(server, service));
        return service.getClient();
    }

    private record ServicePair(LdapService server, LdapClientService service) {}

    /** Runs the full operation surface on an attached client core. */
    private static void exercise(LdapClient client) throws IOException {
        assertThat(client.bind("cn=admin,dc=example,dc=com", "secret")
                .result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
        assertThat(client.bindAnonymous().result().resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);

        assertThat(client.search("dc=example,dc=com", SearchScope.WHOLE_SUBTREE,
                SearchFilter.present("objectClass"))).hasSizeGreaterThanOrEqualTo(4);

        var equality = client.search("dc=example,dc=com", SearchScope.WHOLE_SUBTREE,
                SearchFilter.equalityMatch("cn", "John Doe"));
        assertThat(equality).hasSize(1);
        assertThat(equality.get(0).objectName())
                .isEqualTo("cn=John Doe,ou=People,dc=example,dc=com");

        assertThat(client.search("ou=People,dc=example,dc=com", SearchScope.SINGLE_LEVEL,
                SearchFilter.present("objectClass"))).hasSize(2);

        assertThat(client.search("cn=John Doe,ou=People,dc=example,dc=com",
                SearchScope.BASE_OBJECT, SearchFilter.present("objectClass"),
                List.of("cn", "mail"))).hasSize(1);

        assertThat(client.compare("cn=John Doe,ou=People,dc=example,dc=com", "cn", "John Doe"))
                .isTrue();
        assertThat(client.compare("cn=John Doe,ou=People,dc=example,dc=com", "cn", "Jane"))
                .isFalse();

        // add → verify → delete → verify
        assertThat(client.add("cn=New User,ou=People,dc=example,dc=com", List.of(
                LdapAttribute.of("objectClass", "person"),
                LdapAttribute.of("cn", "New User"),
                LdapAttribute.of("sn", "User")
        )).result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
        assertThat(client.search("dc=example,dc=com", SearchScope.WHOLE_SUBTREE,
                SearchFilter.equalityMatch("cn", "New User"))).hasSize(1);
        assertThat(client.delete("cn=New User,ou=People,dc=example,dc=com")
                .result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
        assertThat(client.search("dc=example,dc=com", SearchScope.WHOLE_SUBTREE,
                SearchFilter.equalityMatch("cn", "New User"))).isEmpty();

        // modify → verify
        assertThat(client.modify("cn=John Doe,ou=People,dc=example,dc=com",
                List.of(new ModifyRequest.Change(ModifyRequest.ModifyOperation.REPLACE,
                        LdapAttribute.of("mail", "newemail@example.com"))))
                .result().resultCode()).isEqualTo(LdapResultCode.SUCCESS);
        var modified = client.search("cn=John Doe,ou=People,dc=example,dc=com",
                SearchScope.BASE_OBJECT, SearchFilter.present("objectClass"), List.of("mail"));
        assertThat(modified.get(0).attributes().get(0).firstValueAsString())
                .isEqualTo("newemail@example.com");

        // rename
        assertThat(client.modifyDn("cn=Jane Smith,ou=People,dc=example,dc=com",
                "cn=Janet Smith", true, null).result().resultCode())
                .isEqualTo(LdapResultCode.SUCCESS);

        // paged search (the control round trip; the test backend answers
        // the whole set in one page, echoed control carries no cookie)
        assertThat(client.searchPaged("dc=example,dc=com", SearchScope.WHOLE_SUBTREE,
                SearchFilter.equalityMatch("objectClass", "person"), 1)).hasSize(2);
    }

    @Test
    void testFullOperationSurface() throws Exception {
        var client = connectClient(seededBackend());
        exercise(client);
        client.unbind();
    }

    @Test
    void testBindInvalidCredentials() throws Exception {
        var client = connectClient(seededBackend());
        assertThat(client.bind("cn=admin,dc=example,dc=com", "wrong")
                .result().resultCode()).isEqualTo(LdapResultCode.INVALID_CREDENTIALS);
    }

    @Test
    void testAddDuplicateEntryFails() throws Exception {
        var client = connectClient(seededBackend());
        client.bindAnonymous();
        assertThat(client.add("cn=John Doe,ou=People,dc=example,dc=com",
                List.of(LdapAttribute.of("cn", "John Doe"))).result().resultCode())
                .isEqualTo(LdapResultCode.ENTRY_ALREADY_EXISTS);
    }

    @Test
    void testDeleteNonExistentFails() throws Exception {
        var client = connectClient(seededBackend());
        client.bindAnonymous();
        assertThat(client.delete("cn=Nobody,dc=example,dc=com")
                .result().resultCode()).isEqualTo(LdapResultCode.NO_SUCH_OBJECT);
    }

    @Test
    void testConnectToUnreachableServerFailsBounded() {
        // The service branch must fail the connect, not hang it: a
        // refused loopback port fails fast (PLAN: no unbounded connects).
        var service = LdapClientService.builder("127.0.0.1", 1)
                .connectTimeout(2000).build();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> service.connect(ctx)).isInstanceOf(RuntimeException.class);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs).isLessThan(5000);
    }
}
