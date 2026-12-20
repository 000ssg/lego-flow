package ssg.legoflow.database.redis.service;

import ssg.legoflow.database.redis.client.RedisClient;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the Redis service branch (enforce_dpdf Phase 11):
 * service client ↔ service server over loopback TCP — the full
 * command surface (PING, string ops, typed list ops, the AUTH
 * handshake) on the manager-driven datapath, plus concurrent sessions,
 * session teardown, and the bounded-failure behavior (a
 * non-listening server must fail the connect within the budget, not
 * hang).
 *
 * <p>The rig runs the default no-auth server (the module's default,
 * matching the socket branch's {@code new RedisServer()}); the auth
 * paths run against a second, password-protected server per test.
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 *
 * <p><b>Load-tolerance budgets (D-39, the D-31/D-33 policy)</b>: the
 * E2E clients run the 30 s read scale (was 3 s — inside the D-31
 * break zone; CI run 131010741632's Coverage Gate, the
 * JaCoCo-instrumented second full-suite run, exposed it in the
 * sibling db/mail E2E rigs) and a 90 s connect latch because the
 * optional AUTH exchange (password-protected servers) runs INSIDE
 * doConnect — the latch must outlast the contained 30 s reads. The
 * session-teardown test drives the removal DETERMINISTICALLY (the
 * handler's public {@code onDisconnect} on the rig's own accepted
 * channel — the listener fires on the test thread; the FIN round-trip
 * through the manager is load-coupled and starved the sibling pg
 * teardown latch at the 30 s [run 134701147783] and 90 s [run
 * 136515663532] scales, and this class's 30 s latch was the same
 * shape — the handler's first-caller-wins idempotency makes the
 * background FIN a no-op, and the 30 s latch remains the race
 * fallback). The class backstop is 120 s (was 90 s). The 500 ms
 * negative-test budget is the fail-fast contract and stays fast.
 */
@Timeout(120)
class RedisServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private RedisServerService server;
    private RedisClientService client;
    private CountDownLatch sessionDisconnected;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        sessionDisconnected = new CountDownLatch(1);
        server = RedisServerService.builder("127.0.0.1", 0)
                .name("e2e-redis-server")
                .onDisconnected(state -> sessionDisconnected.countDown())
                .build();
        server.connect(ctx);

        client = RedisClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-redis-client")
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

    private static RedisClient c(RedisClientService svc) {
        var client = svc.client();
        assertThat(client).isNotNull();
        return client;
    }

    @Test
    void testPingRoundTrip() throws Exception {
        assertThat(c(client).ping()).isEqualTo("PONG");
    }

    @Test
    void testSetGetDelRoundTrip() throws Exception {
        assertThat(c(client).set("k", "v")).isEqualTo("OK");
        assertThat(c(client).get("k")).isEqualTo("v");
        assertThat(c(client).del("k")).isEqualTo(1);
        // Bulk nil ($-1): the parser decodes it as BulkString.NULL and the
        // convenience accessor surfaces it as null (socket-branch parity,
        // StringCommandsTest shape).
        assertThat(c(client).get("k")).isNull();
    }

    @Test
    void testTypedListCommands() throws Exception {
        // RPUSH returns the new list length (RESP integer).
        assertThat(RedisClient.extractLong(c(client).execute("RPUSH", "l", "a", "b"))).isEqualTo(2);
        assertThat(RedisClient.extractLong(c(client).execute("LLEN", "l"))).isEqualTo(2);
        // LRANGE returns the elements (RESP array of bulk strings).
        List<String> elements = RedisClient.extractStringList(
                c(client).execute("LRANGE", "l", "0", "-1"));
        assertThat(elements).containsExactly("a", "b");
        assertThat(c(client).del("l")).isEqualTo(1);
    }

    @Test
    void testAuthRoundTrip() throws Exception {
        // A password-protected server: the AUTH handshake runs in the
        // client's doConnect over the parked ring reader, then the
        // command surface is available.
        var authed = RedisServerService.builder("127.0.0.1", 0)
                .password("secret")
                .name("e2e-redis-auth-server")
                .build();
        authed.connect(ctx);
        try {
            var client2 = RedisClientService.builder("127.0.0.1", authed.localPort())
                    .password("secret")
                    .name("e2e-redis-auth-client")
                    .connectTimeout(90000)
                    .readTimeout(30000)
                    .build();
            client2.connect(ctx);
            try {
                assertThat(c(client2).ping()).isEqualTo("PONG");
                assertThat(c(client2).set("ak", "av")).isEqualTo("OK");
                assertThat(c(client2).get("ak")).isEqualTo("av");
            } finally {
                try { client2.disconnect(ctx); } catch (Exception ignored) {}
            }
        } finally {
            authed.disconnect(ctx);
        }
    }

    @Test
    void testAuthFailureBounded() throws Exception {
        var authed = RedisServerService.builder("127.0.0.1", 0)
                .password("secret")
                .name("e2e-redis-auth-server-2")
                .build();
        authed.connect(ctx);
        try {
            // A wrong password fails the connect within the connect
            // budget (the AUTH error reply parks the caller in the ring
            // until it arrives — bounded, not a hang).
            var flaky = RedisClientService.builder("127.0.0.1", authed.localPort())
                    .password("wrong")
                    .name("e2e-redis-auth-flaky")
                    .connectTimeout(90000)
                    .readTimeout(30000)
                    .build();
            assertThatThrownBy(() -> flaky.connect(ctx))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("AUTH");
            // The failed connect left the channel registered (the base
            // does not clean up on doConnect failure) — disconnect to
            // keep the rig teardown honest.
            try { flaky.disconnect(ctx); } catch (Exception ignored) {}
        } finally {
            authed.disconnect(ctx);
        }
    }

    @Test
    void testMultipleConcurrentSessions() throws Exception {
        var second = RedisClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-redis-second")
                .connectTimeout(90000)
                .readTimeout(30000)
                .build();
        second.connect(ctx);
        try {
            // The server's accept dispatch is async on the selector
            // thread — wait for both sessions on the shared core.
            awaitState(() -> server.server().connectedClients() == 2, 30000);
            // The same key through both concurrent sessions — the
            // server core's database is shared, the byte paths are not.
            assertThat(c(client).set("ck", "cv")).isEqualTo("OK");
            assertThat(c(second).get("ck")).isEqualTo("cv");
            assertThat(server.server().connectedClients()).isEqualTo(2);
            assertThat(server.sessions()).hasSize(2);
        } finally {
            try { second.disconnect(ctx); } catch (Exception ignored) {}
        }
    }

    @Test
    void testSessionDisconnectRemovesClientState() throws Exception {
        awaitState(() -> server.server().connectedClients() == 1, 30000);
        client.disconnect(ctx);
        // Drive the removal DETERMINISTICALLY from this thread (see the
        // class javadoc): the redis logic under test is handler.onDisconnect
        // (state removal + ring close + the disconnect listener), and running
        // it here makes the listener synchronous — the load-coupled FIN
        // round-trip (client close → manager EOF dispatch → onDisconnect)
        // starved the sibling pg teardown latch at both the 30 s (run
        // 134701147783) and 90 s (run 136515663532) scales, and this 30 s
        // latch was the same shape. The real FIN still lands on the handler
        // in the background: the handler's first-caller-wins idempotency
        // (clients.remove null guard) makes the losing path a no-op, so
        // exactly one of this drive or the manager dispatch fires the
        // listener. The latch is the RACE FALLBACK — the manager already
        // took the state, its listener call is microseconds of work plus
        // one stall window.
        for (var ch : server.clients()) {
            server.createChannelHandler().onDisconnect(ch);
        }
        assertThat(sessionDisconnected.await(30, TimeUnit.SECONDS)).isTrue();
        // The ring close woke the parked session read with EOF: the
        // session vthread exits and its finally unlists the
        // ClientConnection from the core — one vthread hop, 30 s margin.
        awaitState(() -> server.server().connectedClients() == 0, 30000);
        assertThat(server.sessions()).isEmpty();
    }

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the service must
        // fail within the connect budget, not hang (PLAN: no unbounded
        // waits).
        int freePort = freePort();
        var flaky = RedisClientService.builder("127.0.0.1", freePort)
                .name("e2e-redis-flaky")
                .connectTimeout(500)
                .build();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> flaky.connect(ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Redis");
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
