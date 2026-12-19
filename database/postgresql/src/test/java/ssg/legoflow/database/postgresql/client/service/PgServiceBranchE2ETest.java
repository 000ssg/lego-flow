package ssg.legoflow.database.postgresql.client.service;

import ssg.legoflow.database.postgresql.client.PgClient;
import ssg.legoflow.database.postgresql.client.PgResult;
import ssg.legoflow.database.postgresql.client.PgStatement;
import ssg.legoflow.database.postgresql.server.PgServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the PostgreSQL service branch (enforce_dpdf Phase 10):
 * service client ↔ service server over loopback TCP — the full
 * request/response surface (query, execute, prepared statements,
 * parameter statuses) on the manager-driven datapath, plus concurrent
 * sessions, session teardown, and the bounded-failure behavior (a
 * non-listening server must fail the connect within the budget, not
 * hang).
 *
 * <p>The rig runs the default TRUST-auth server (the module's default,
 * matching the socket branch's {@code new PgServer()}); the auth paths
 * (cleartext/MD5/SCRAM) are covered by the existing unit suite, so
 * there is no auth-failure test here.
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 *
 * <p><b>Load-tolerance budgets (D-39, the D-31/D-33 policy)</b>: the
 * E2E clients run the 30 s read scale (was 3 s — inside the D-31
 * break zone; CI run 131010741632's Coverage Gate, the
 * JaCoCo-instrumented second full-suite run, failed the startup
 * exchange with "No data received within 3000 ms") and a 90 s
 * connect latch because the startup exchange (backend greeting,
 * auth request, parameter status, ready) runs INSIDE doConnect —
 * the latch must outlast the contained 30 s reads. The
 * session-teardown latch rides the 90 s scale (was 30 s): its
 * dispatch chain (client close → FIN → server EOF dispatch → the
 * session vthread's finally → the disconnect listener) starved
 * past the 30 s budget on the weakest machine running the full
 * suite (CI run 134701147783, macos: exactly 30.02 s) — a whole-
 * JVM stall the 30 s scale was not sized for. The class backstop
 * is 180 s (was 120 s): the teardown test's worst-case sum is the
 * 30 s setup poll + 90 s latch + 30 s unlist poll (150 s), and the
 * backstop must outlast it. The 500 ms negative-test budget is
 * the fail-fast contract and stays fast.
 */
@Timeout(180)
class PgServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private PgServerService server;
    private PgClientService client;
    private CountDownLatch sessionDisconnected;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        sessionDisconnected = new CountDownLatch(1);
        server = PgServerService.builder("127.0.0.1", 0)
                .name("e2e-pg-server")
                .onDisconnected(state -> sessionDisconnected.countDown())
                .build();
        // The shared server core exists from build time — seed the
        // database before any client connects.
        var db = server.server().database();
        db.execute("CREATE TABLE IF NOT EXISTS shared (id int4, name varchar)");
        server.connect(ctx);

        client = PgClientService.builder("127.0.0.1", server.localPort())
                .username("test").database("testdb")
                .name("e2e-pg-client")
                .connectTimeout(90000)
                .readTimeout(30000)
                .build();
        client.connect(ctx);
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    /** Bounded wait for a state condition (the manager's dispatch is async). */
    private static void awaitState(java.util.function.Supplier<Boolean> condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.get()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("state not reached within " + timeoutMs + " ms");
            }
            Thread.sleep(10);
        }
    }

    private static PgClient c(PgClientService svc) {
        var client = svc.client();
        assertThat(client).isNotNull();
        return client;
    }

    @Test
    void testQueryRoundTrip() throws Exception {
        c(client).execute("CREATE TABLE t1 (id int4, name varchar)");
        assertThat(c(client).execute("INSERT INTO t1 (id, name) VALUES (1, 'Alice')")).isEqualTo(1);
        PgResult r = c(client).query("SELECT * FROM t1");
        assertThat(r.rowCount()).isEqualTo(1);
        // PgResult is random-access (row, column) — no cursor to advance.
        assertThat(r.getInt(0, "id")).isEqualTo(1);
        assertThat(r.getString(0, "name")).isEqualTo("Alice");
    }

    @Test
    void testExecuteAndCommandTag() throws Exception {
        c(client).execute("CREATE TABLE t2 (id int4)");
        PgResult r = c(client).query("INSERT INTO t2 (id) VALUES (7)");
        assertThat(r.commandTag()).isEqualTo("INSERT 0 1");
        assertThat(r.affectedRows()).isEqualTo(1);
    }

    @Test
    void testPreparedStatementRoundTrip() throws Exception {
        c(client).execute("CREATE TABLE ps1 (id int4, name varchar)");
        try (PgStatement ins = c(client).prepare("INSERT INTO ps1 (id, name) VALUES ($1, $2)")) {
            ins.execute("42", "Bob");
        }
        try (PgStatement sel = c(client).prepare("SELECT name FROM ps1 WHERE id = $1")) {
            PgResult r = sel.execute("42");
            assertThat(r.rowCount()).isEqualTo(1);
            assertThat(r.getString(0, "name")).isEqualTo("Bob");
        }
    }

    @Test
    void testAggregateQuery() throws Exception {
        c(client).execute("CREATE TABLE agg (id int4)");
        c(client).execute("INSERT INTO agg (id) VALUES (1)");
        c(client).execute("INSERT INTO agg (id) VALUES (2)");
        PgResult r = c(client).query("SELECT COUNT(*) AS n FROM agg");
        assertThat(r.rowCount()).isEqualTo(1);
        assertThat(r.getInt(0, "n")).isEqualTo(2);
    }

    @Test
    void testParameterStatusesArrive() throws Exception {
        // The startup handshake's ParameterStatus messages land on the
        // parked ring reader — the shared core exposes them.
        awaitState(() -> c(client).connection().serverParameters().containsKey("server_version"), 30000);
        assertThat(c(client).connection().serverParameters().get("server_version")).isEqualTo("16.0");
    }

    @Test
    void testMultipleConcurrentSessions() throws Exception {
        var second = PgClientService.builder("127.0.0.1", server.localPort())
                .username("test").database("testdb")
                .name("e2e-pg-second")
                .connectTimeout(90000)
                .readTimeout(30000)
                .build();
        second.connect(ctx);
        try {
            // The server's accept dispatch is async on the selector
            // thread — wait for both session states on the shared core.
            awaitState(() -> server.server().sessionCount() == 2, 30000);
            // A bare "SELECT 1" has no FROM clause, which the in-memory
            // engine does not support — run the same row-returning query
            // through both concurrent sessions (setup seeded `shared`).
            c(client).execute("INSERT INTO shared (id) VALUES (1)");
            assertThat(c(client).query("SELECT id FROM shared WHERE id = 1").rowCount()).isEqualTo(1);
            assertThat(c(second).query("SELECT id FROM shared WHERE id = 1").rowCount()).isEqualTo(1);
            assertThat(server.server().sessionCount()).isEqualTo(2);
            assertThat(server.sessions()).hasSize(2);
        } finally {
            try { second.disconnect(ctx); } catch (Exception ignored) {}
        }
    }

    @Test
    void testSessionDisconnectRemovesClientState() throws Exception {
        awaitState(() -> server.server().sessionCount() == 1, 30000);
        client.disconnect(ctx);
        // The server handler tears down the session state on the
        // selector thread — wait for the disconnect listener, then for
        // the session vthread's finally to unlist it from the core.
        // 90 s scale: the listener fires in a single manager dispatch
        // when the selector is fed, so this budget only absorbs a
        // whole-JVM stall — which outlasted 30 s on the macos full-
        // suite agent (run 134701147783: exactly 30.02 s).
        assertThat(sessionDisconnected.await(90, TimeUnit.SECONDS)).isTrue();
        awaitState(() -> server.server().sessionCount() == 0, 30000);
        assertThat(server.sessions()).isEmpty();
    }

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the service must
        // fail within the connect budget, not hang (PLAN: no unbounded
        // waits).
        int freePort = freePort();
        var flaky = PgClientService.builder("127.0.0.1", freePort)
                .username("test").database("testdb")
                .name("e2e-pg-flaky")
                .connectTimeout(500)
                .build();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> flaky.connect(ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("PostgreSQL");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs).isLessThan(5000);
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var s = java.nio.channels.ServerSocketChannel.open()) {
            s.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            return ((java.net.InetSocketAddress) s.getLocalAddress()).getPort();
        }
    }
}
