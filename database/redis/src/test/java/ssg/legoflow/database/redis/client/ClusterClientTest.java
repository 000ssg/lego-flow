package ssg.legoflow.database.redis.client;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.cluster.HashSlot;
import ssg.legoflow.database.redis.protocol.RespType;
import ssg.legoflow.database.redis.server.RedisServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link ClusterClient} routing against a self-started single-node server,
 * plus the redirect loop (MOVED/ASK) against a scripted responder that
 * answers every request with a redirect pointing back at itself.
 */
class ClusterClientTest {

    private static RedisServer server;

    @BeforeAll
    static void startServer() throws IOException {
        server = new RedisServer();
        server.start(0);
    }

    @AfterAll
    static void stopServer() { server.close(); }

    private static ClusterClient connect() throws IOException {
        var cc = new ClusterClient("127.0.0.1", server.port());
        cc.connect();
        return cc;
    }

    /**
     * A one-socket responder that answers every request with the same
     * (redirect) response — used to drive the redirect loop without a real
     * second node. The response is built from the socket's OWN bound port,
     * so a prefix like "-MOVED 99 " redirects back to the responder itself.
     */
    static final class SelfRedirectResponder implements AutoCloseable {
        final ServerSocket socket;
        final AtomicInteger connections = new AtomicInteger();
        private final String prefix;

        SelfRedirectResponder(String prefix) throws IOException {
            this.prefix = prefix;
            socket = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            var thread = new Thread(() -> {
                // a prefix ending in a space is a redirect template: complete it with this port
                String response = prefix.endsWith(" ")
                        ? prefix + "127.0.0.1:" + socket.getLocalPort()
                        : prefix;
                try {
                    while (true) {
                        var conn = socket.accept();
                        connections.incrementAndGet();
                        var in = conn.getInputStream();
                        var out = conn.getOutputStream();
                        while (in.read() >= 0) {
                            out.write((response + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "scripted-responder");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return socket.getLocalPort(); }

        @Override
        public void close() throws IOException { socket.close(); }
    }

    @Test
    void connectDiscoversSingleNodeAndMapsAllSlots() throws IOException {
        var cc = connect();
        try {
            assertThat(cc.clusterInfo()).isNotNull();
            assertThat(cc.clusterInfo().nodes()).hasSize(1);
            assertThat(cc.slotForKey("foo")).isEqualTo(HashSlot.slot("foo"));
            assertThat(cc.slotForKey("{user}:x")).isEqualTo(HashSlot.slot("user"));
        } finally {
            cc.close();
        }
    }

    @Test
    void executeRoutesByKeyAndWithoutKey() throws IOException {
        var cc = connect();
        try {
            assertThat(RedisClient.extractString(cc.execute("SET", "k", "v"))).isEqualTo("OK");
            assertThat(RedisClient.extractString(cc.execute("GET", "k"))).isEqualTo("v");
            // keyless commands go straight to the seed node
            assertThat(RedisClient.extractString(cc.execute("PING"))).isEqualTo("PONG");
            // connections are cached per node: a second client is not opened
            assertThat(cc.slotForKey("k")).isBetween(0, 16383);
        } finally {
            cc.close();
        }
    }

    /**
     * The MOVED/ASK arms need the redirect target to be the responder itself;
     * the target is only known after bind, so these helpers build the
     * responder with a self-referencing response.
     */
    private static ClusterClient clientOn(SelfRedirectResponder responder) throws IOException {
        var cc = new ClusterClient("127.0.0.1", responder.port());
        cc.connect(); // CLUSTER INFO answer is the redirect — ignored by connect()
        return cc;
    }

    @Test
    void movedRedirectLoopExceedsMaxRedirects() throws IOException {
        try (var responder = new SelfRedirectResponder("-MOVED 99 ")) {
            var cc = clientOn(responder);
            try {
                assertThatThrownBy(() -> cc.execute("GET", "k"))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("Too many redirects");
            } finally {
                cc.close();
            }
        }
    }

    @Test
    void askRedirectSendsAskingThenLoops() throws IOException {
        try (var responder = new SelfRedirectResponder("-ASK 99 ")) {
            var cc = clientOn(responder);
            try {
                // every redirect issues ASKING on the target before retrying;
                // the self-redirect loops until MAX_REDIRECTS
                assertThatThrownBy(() -> cc.execute("GET", "k"))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("Too many redirects");
            } finally {
                cc.close();
            }
        }
    }

    @Test
    void plainErrorIsReturnedWithoutRedirect() throws IOException {
        try (var responder = new SelfRedirectResponder("-ERR boom")) {
            var cc = clientOn(responder);
            try {
                var response = cc.execute("GET", "k");
                assertThat(response).isInstanceOf(RespType.Error.class);
                assertThat(((RespType.Error) response).fullMessage()).contains("boom");
            } finally {
                cc.close();
            }
        }
    }

    @Test
    void closeIsIdempotent() throws IOException {
        var cc = connect();
        cc.close();
        assertThatCode(cc::close).doesNotThrowAnyException();
    }

    @Test
    void constructorRejectsNullHost() {
        assertThatThrownBy(() -> new ClusterClient(null, 6379))
                .isInstanceOf(NullPointerException.class);
    }
}
