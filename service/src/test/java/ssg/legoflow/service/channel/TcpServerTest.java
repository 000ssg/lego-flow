package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the generic TCP server: bind/accept/handler
 * dispatch on loopback, the double-start guard, idempotent stop,
 * close, and the port accessor before and after start.
 */
class TcpServerTest {

    @Test
    void startBindsAndDispatchesConnectionsToTheHandler() throws Exception {
        var latch = new CountDownLatch(1);
        var seen = new CopyOnWriteArrayList<Socket>();
        var dispatcher = new TcpServer(0, s -> {
            seen.add(s);
            latch.countDown();
        });
        dispatcher.start();
        assertThat(dispatcher.getPort()).as("bound ephemeral port").isGreaterThan(0);

        var client = new Socket("127.0.0.1", dispatcher.getPort());
        assertThat(latch.await(5, TimeUnit.SECONDS)).as("handler invoked").isTrue();
        assertThat(seen).hasSize(1);

        // The handler's socket is a live connection: echo a byte back.
        var in = new byte[1];
        var reader = Thread.ofVirtual().start(() -> {
            try {
                int n = 0;
                while (n < in.length) n += seen.get(0).getInputStream().read(in, n, in.length - n);
            } catch (IOException ignored) { /* client closed */ }
        });
        client.getOutputStream().write(42);
        client.getOutputStream().flush();
        reader.join(TimeUnit.SECONDS.toMillis(5));
        assertThat((int) in[0]).isEqualTo(42);

        client.close();
        seen.get(0).close();
        dispatcher.stop();
    }

    @Test
    void doubleStartThrows() throws Exception {
        var server = new TcpServer(0, s -> {});
        server.start();
        assertThatThrownBy(server::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already started");
        server.stop();
    }

    @Test
    void stopIsIdempotent() throws Exception {
        var server = new TcpServer(0, s -> {});
        server.start();
        server.stop();
        assertThatCode(server::stop).doesNotThrowAnyException();
        assertThatCode(server::close).doesNotThrowAnyException();
    }

    @Test
    void closeStopsAccepting() throws Exception {
        var server = new TcpServer(0, s -> {});
        server.start();
        int port = server.getPort();
        server.close();
        assertThatThrownBy(() -> new Socket("127.0.0.1", port).connect(new java.net.InetSocketAddress("127.0.0.1", port), 2000))
                .isInstanceOf(IOException.class);
    }

    @Test
    void getPortBeforeStartReturnsTheConfiguredPort() {
        var server = new TcpServer(12345, s -> {});
        assertThat(server.getPort()).isEqualTo(12345);
    }

    @Test
    void connectionSurvivesClientClose() throws Exception {
        // A client disconnect must not kill the accept loop: a second
        // client is still dispatched.
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var n = new java.util.concurrent.atomic.AtomicInteger(0);
        var server = new TcpServer(0, s -> (n.incrementAndGet() == 1 ? first : second).countDown());
        server.start();
        var c1 = new Socket("127.0.0.1", server.getPort());
        assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
        c1.close();
        var c2 = new Socket("127.0.0.1", server.getPort());
        assertThat(second.await(5, TimeUnit.SECONDS)).as("accept loop survived the first client's close").isTrue();
        c2.close();
        server.stop();
    }
}
