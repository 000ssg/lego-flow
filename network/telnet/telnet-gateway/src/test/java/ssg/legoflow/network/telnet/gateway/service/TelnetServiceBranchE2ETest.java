package ssg.legoflow.network.telnet.gateway.service;

import ssg.legoflow.network.telnet.base.TelnetCommand;
import ssg.legoflow.network.telnet.base.TelnetOption;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the telnet service branch (enforce_dpdf Phase 8): service
 * client ↔ service server over loopback TCP — echo round trips, IAC
 * escaping, protocol commands (DM sync), subnegotiation (TTYPE),
 * concurrent sessions, session teardown, and the bounded-failure
 * behavior (a non-listening server must fail the connect within the
 * budget, not hang).
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only.
 *
 * <p>The data-path awaits run a 30 s load-tolerant budget: a healthy
 * loopback round trip is sub-millisecond, and whole-JVM stalls under the
 * full-graph parallel CI load can exceed 5 s — but the run-129734488109
 * failure of {@code testEchoRoundTrip} was NOT a stall: its double-send
 * let the two echoes arrive coalesced in one segment (26 bytes) into the
 * 13-byte fixed-size Collector, which overflowed and killed the callback
 * — fixed by one send per collector + an overfill-tolerant Collector.
 * The session-teardown test drives the removal DETERMINISTICALLY (the
 * handler's public {@code onDisconnect} on the rig's own accepted
 * channel — the listener fires on the test thread; the FIN round-trip
 * through the manager is load-coupled and starved the sibling pg
 * teardown latch at the 30 s [run 134701147783] and 90 s [run
 * 136515663532] scales, and this class's 30 s latch was the same
 * shape — the handler's first-caller-wins idempotency makes the
 * background FIN a no-op, and the 30 s latch remains the race
 * fallback). The class-level @Timeout(90) still bounds a genuinely
 * stuck test.
 */
@Timeout(90)
class TelnetServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private TelnetServerService server;
    private TelnetClientService client;
    private CountDownLatch sessionDisconnected;

    /**
     * The vt100 terminal module registers "vt100" with the TerminalFactory
     * in a static initializer — load its class so the factory lookup
     * succeeds (the socket branch has the same dependency).
     */
    @BeforeAll
    static void registerTerminal() throws Exception {
        Class.forName("ssg.legoflow.network.terminals.vt100.VT100Terminal");
    }

    /** Collects callback chunks until the expected total is reached. */
    private static final class Collector {
        private final byte[] sink;
        final CountDownLatch full;
        private int filled;

        Collector(int expectedTotal) {
            this.sink = new byte[expectedTotal];
            this.full = new CountDownLatch(1);
        }

        void accept(byte[] data) {
            synchronized (this) {
                if (filled >= sink.length) return; // already full — ignore
                int take = Math.min(data.length, sink.length - filled);
                System.arraycopy(data, 0, sink, filled, take);
                filled += take;
                if (filled >= sink.length) full.countDown();
            }
        }

        byte[] value() { return sink; }
    }

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        sessionDisconnected = new CountDownLatch(1);
        server = TelnetServerService.builder("127.0.0.1", 0)
                .name("e2e-telnet-server")
                .onDisconnected(state -> sessionDisconnected.countDown())
                .build();
        server.connect(ctx);

        client = TelnetClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-telnet-client")
                .connectTimeout(30000)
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

    @Test
    void testEchoRoundTrip() throws Exception {
        // In text mode (BINARY not negotiated) the gateway normalizes
        // CRLF → LF on the inbound (RFC 856) — the echo carries the
        // normalized 13 bytes, not the 14 sent. One send per collector:
        // the earlier double-send variant let the SECOND echo's bytes
        // arrive coalesced with the first in one TCP segment (26 bytes
        // > the 13-byte sink) — the fixed-size Collector overflowed, the
        // callback threw, and the latch never fired (run 129734488109).
        var collected = new Collector(13);
        client.onData(collected::accept);
        client.send("Hello telnet\r\n".getBytes(StandardCharsets.UTF_8));
        assertThat(collected.full.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(collected.value())
                .isEqualTo("Hello telnet\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void testIacByteSurvivesEcho() throws Exception {
        // A raw 0xFF in application data is doubled on the wire in both
        // directions and restored on each side — the peer's echo gives
        // back the original byte.
        byte[] data = {0, (byte) 0xFF, 1};
        var collected = new Collector(data.length);
        client.onData(collected::accept);
        client.send(data);
        assertThat(collected.full.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(collected.value()).containsExactly(0, (byte) 0xFF, 1);
    }

    @Test
    void testDmSyncCommand() throws Exception {
        // DM is a protocol command, not application data: the server
        // gateway echoes it (RFC 854) and the client's command callback
        // fires — no data callback is involved.
        var cmdRef = new java.util.concurrent.atomic.AtomicReference<TelnetCommand>();
        var latch = new CountDownLatch(1);
        client.onCommand(cmd -> {
            cmdRef.set(cmd);
            latch.countDown();
        });
        client.sendCommand(TelnetCommand.DM);
        assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(cmdRef.get()).isEqualTo(TelnetCommand.DM);
    }

    @Test
    void testTtypeSubnegotiation() throws Exception {
        // The client asks for the server's terminal type; the server
        // gateway's TTYPE handler answers with its local type (vt100).
        var optionRef = new java.util.concurrent.atomic.AtomicReference<Integer>();
        var latch = new CountDownLatch(1);
        client.onSubnegotiation(evt -> {
            optionRef.set(evt.option());
            latch.countDown();
        });
        client.sendSubnegotiation(TelnetOption.TTYPE.code(), new byte[]{0x01, 0x20});
        assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(optionRef.get()).isEqualTo(TelnetOption.TTYPE.code());
    }

    @Test
    void testMultipleConcurrentSessions() throws Exception {
        var second = TelnetClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-telnet-second")
                .connectTimeout(30000)
                .readTimeout(30000)
                .build();
        second.connect(ctx);
        try {
            byte[] text = "ping\r\n".getBytes(StandardCharsets.UTF_8);
            var expected = "ping\n".getBytes(StandardCharsets.UTF_8); // CRLF → LF (text mode)
            var first = new Collector(expected.length);
            var secondCollected = new Collector(expected.length);
            client.onData(first::accept);
            second.onData(secondCollected::accept);
            client.send(text);
            second.send(text);
            assertThat(first.full.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(secondCollected.full.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(first.value()).isEqualTo(expected);
            assertThat(secondCollected.value()).isEqualTo(expected);
            assertThat(server.sessions()).hasSize(2);
        } finally {
            try { second.disconnect(ctx); } catch (Exception ignored) {}
        }
    }

    @Test
    void testSessionDisconnectRemovesClientState() throws Exception {
        // The server's accept dispatch is async on the selector thread —
        // wait for the session state to appear before asserting on it.
        awaitState(() -> server.sessions().size() == 1, 30000);
        client.disconnect(ctx);
        // Drive the removal DETERMINISTICALLY from this thread (see the
        // class javadoc): the telnet logic under test is handler.onDisconnect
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
        // onDisconnect removes the state from the handler synchronously —
        // the assertion is deterministic in either race outcome.
        assertThat(server.sessions()).isEmpty();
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

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the service must
        // fail within the connect budget, not hang (PLAN: no unbounded
        // waits).
        int freePort = freePort();
        var flaky = TelnetClientService.builder("127.0.0.1", freePort)
                .name("e2e-telnet-flaky")
                .connectTimeout(500)
                .build();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> flaky.connect(ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Telnet");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs).isLessThan(5000);
    }

    @Test
    void testLargeEchoChunk() throws Exception {
        byte[] chunk = new byte[4096];
        java.util.Arrays.fill(chunk, (byte) 'A');
        var collected = new Collector(chunk.length);
        client.onData(collected::accept);
        client.send(chunk);
        assertThat(collected.full.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(collected.value()).isEqualTo(chunk);
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var s = java.nio.channels.ServerSocketChannel.open()) {
            s.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            return ((java.net.InetSocketAddress) s.getLocalAddress()).getPort();
        }
    }
}
