package ssg.legoflow.network.telnet.gateway;

import ssg.legoflow.network.telnet.negotiation.GatewayNegotiator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the telnet SOCKET branch (the high-rate alternative kept by
 * D-24): socket client ↔ socket server over loopback TCP — echo round
 * trips with IAC escaping, connection handlers, the builder/accessor
 * surface, and bounded connect failure. The service branch has its own
 * E2E (service/TelnetServiceBranchE2ETest); the two share the
 * TelnetConnection/TelnetGateway core, so the assertions mirror it.
 *
 * <p>Load-tolerance scale (D-31/D-38): data-path latches run 30 s — a
 * healthy loopback round trip is sub-millisecond, but whole-JVM stalls
 * under full-graph CI load can exceed 5 s. The class backstop (90 s)
 * outlasts a single stall regime, matching the sibling service suite.
 * The negative connect budget asserts the fail-fast contract and stays
 * at its fast value.
 *
 * @since 0.2.0
 */
@Timeout(90)
class TelnetSocketBranchE2ETest {

    private TelnetServer server;
    private TelnetClient client;

    /**
     * The vt100 terminal module registers "vt100" with the TerminalFactory
     * in a static initializer — load its class so the server's per-session
     * factory lookup succeeds.
     */
    @BeforeAll
    static void registerTerminal() throws Exception {
        Class.forName("ssg.legoflow.network.terminals.vt100.VT100Terminal");
    }

    @BeforeEach
    void startRig() throws Exception {
        server = TelnetServer.builder()
                .port(0)   // ephemeral — the rig never collides with a live 23
                .build();
        server.start();
        client = TelnetClient.builder()
                .connect("127.0.0.1", server.getPort())
                .connectTimeout(30000)
                .build();
        client.start();
    }

    @AfterEach
    void stopRig() {
        // Client first: its close drops the session socket, so the
        // server's per-session reader exits before the server stops.
        if (client != null) {
            try { client.close(); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.stop(); } catch (Exception ignored) {}
        }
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

    @Test
    void testEchoRoundTrip() throws Exception {
        // One send per collector (D-31): a double send can arrive
        // coalesced and overflow the fixed-size sink. Text mode
        // (BINARY not negotiated) normalizes inbound CRLF → LF, so the
        // echo is the 13 normalized bytes, not the 14 sent.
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
    void testConnectionHandlerAndSessionListenerFire() throws Exception {
        // Its own server (the rig server from @BeforeEach stays untouched
        // and is torn down in @AfterEach).
        var handlerFired = new AtomicBoolean(false);
        var listenerFired = new AtomicBoolean(false);
        var sessionRef = new AtomicReference<TelnetServer.TelnetSession>();
        var handled = TelnetServer.builder()
                .port(0)
                .onConnection(s -> { handlerFired.set(true); sessionRef.set(s); })
                .onSession(s -> listenerFired.set(true))
                .build();
        handled.start();
        var handledClient = TelnetClient.builder()
                .connect("127.0.0.1", handled.getPort())
                .connectTimeout(30000)
                .build();
        handledClient.start();
        try {
            // The acceptor dispatch is async — wait for the callbacks.
            awaitState(handlerFired::get, 30000);
            awaitState(listenerFired::get, 30000);
            assertThat(sessionRef.get()).isNotNull();
            assertThat(sessionRef.get().isActive()).isTrue();
            // The session wraps the SERVER-side socket of this very
            // connection: its local port is the server port, its remote
            // port the client's local port.
            assertThat(sessionRef.get().socket().getLocalPort()).isEqualTo(handled.getPort());
            assertThat(((java.net.InetSocketAddress) sessionRef.get().socket().getRemoteSocketAddress()).getPort())
                    .isEqualTo(handledClient.socket().getLocalPort());
        } finally {
            try { handledClient.close(); } catch (Exception ignored) {}
            handled.stop();
        }
    }

    @Test
    void testClientAccessorsAndBuilderSurface() {
        assertThat(client.isConnected()).isTrue();
        assertThat(client.socket()).isNotNull();
        assertThat(client.negotiator()).isInstanceOf(GatewayNegotiator.class);
        // String + byte[] sends share the connection writer.
        assertThatCodeNoThrow(() -> client.send("ping"));
        assertThatCodeNoThrow(() -> client.send(new byte[]{1, 2, 3}));
    }

    @Test
    void testClientBuilderOptions() throws Exception {
        var negotiator = new GatewayNegotiator();
        var bound = TelnetClient.builder()
                .connect("127.0.0.1", server.getPort())
                .bindAddress(InetAddress.getLoopbackAddress())
                .connectTimeout(30000)
                .negotiator(negotiator)
                .build();
        bound.start();
        try {
            assertThat(bound.negotiator()).isSameAs(negotiator);
            assertThat(bound.isConnected()).isTrue();
            // Bind round trip: the local address is the loopback bind.
            assertThat(bound.socket().getLocalAddress())
                    .isEqualTo(InetAddress.getLoopbackAddress());
        } finally {
            bound.close();
        }
    }

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the client must
        // fail within the connect budget, not hang (no unbounded waits).
        int freePort = freePort();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> TelnetClient.builder()
                .connect("127.0.0.1", freePort)
                .connectTimeout(500)
                .build())
                .isInstanceOf(java.io.IOException.class);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs).isLessThan(5000);
    }

    @Test
    void testServerDoubleStartFails() throws Exception {
        assertThatThrownBy(() -> server.start())
                .isInstanceOf(IllegalStateException.class);
        assertThat(server.isRunning()).isTrue();
        assertThat(server.getPort()).isGreaterThan(0);
    }

    /** Bounded wait for a state condition (the acceptor dispatch is async). */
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

    /** No-throw assertion for fire-and-forget send paths. */
    private static void assertThatCodeNoThrow(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            throw new AssertionError("unexpected send failure: " + e.getMessage(), e);
        }
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var s = java.nio.channels.ServerSocketChannel.open()) {
            s.bind(new InetSocketAddress("127.0.0.1", 0));
            return ((InetSocketAddress) s.getLocalAddress()).getPort();
        }
    }
}
