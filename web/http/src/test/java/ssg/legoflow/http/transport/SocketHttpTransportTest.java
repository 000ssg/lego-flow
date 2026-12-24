package ssg.legoflow.http.transport;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Loopback tests for the socket transport: a real ServerSocket plays the
 * peer, so send/receive/timeout/EOF semantics are verified on the wire,
 * not against an in-memory pair.
 */
class SocketHttpTransportTest {

    private static final Duration CONNECT = Duration.ofSeconds(5);
    private static final Duration READ = Duration.ofSeconds(3);

    private record Peer(ServerSocket server, int port, Thread thread) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            try {
                server.close();
            } catch (IOException ignored) {
                // closing is best-effort in tests
            }
            if (thread != null) {
                thread.interrupt();
            }
        }
    }

    /**
     * Starts a loopback peer that runs the given handler for one
     * connection (the handler receives the accepted socket).
     */
    private Peer startPeer(java.util.function.Consumer<Socket> handler) throws IOException {
        var server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        var thread = Thread.ofVirtual().start(() -> {
            try (var client = server.accept()) {
                handler.accept(client);
            } catch (Exception ignored) {
                // handler closed the socket (a close from the handler side)
            }
        });
        return new Peer(server, server.getLocalPort(), thread);
    }

    @Test
    void testConnectSendReceiveRoundTrip() throws Exception {
        try (var peer = startPeer(client -> {
            try {
                var in = client.getInputStream();
                var out = client.getOutputStream();
                var buf = new byte[64];
                int n = in.read(buf); // one chunk: "hello"
                out.write(buf, 0, n);
                out.write('!');
                out.flush();
                // keep the connection open until the client moves on
                client.getInputStream().read(new byte[1]); // blocks until client closes
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var transport = SocketHttpTransport.connect("127.0.0.1", peer.port(), CONNECT, READ);
            transport.send(ByteBuffer.wrap("hello".getBytes()));

            var buffer = ByteBuffer.allocate(16);
            var received = new StringBuilder();
            // The peer sends "hello" and '!' in separate writes — collect
            // them; both are plain reads with a short budget.
            while (received.length() < 6) {
                buffer.clear();
                int n = transport.receiveWithTimeout(buffer, 300, TimeUnit.MILLISECONDS);
                if (n == -1) {
                    if (transport.hasReachedEof()) {
                        break;
                    }
                    continue; // quiet read
                }
                buffer.flip();
                var bytes = new byte[n];
                buffer.get(bytes);
                received.append(new String(bytes));
            }
            assertThat(received.toString()).isEqualTo("hello!");
            transport.close();
        }
    }

    @Test
    void testTimeoutWhileOpenIsNotEof() throws Exception {
        try (var peer = startPeer(client -> {
            try {
                // Accept, send nothing, stay open
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
                // peer torn down
            }
        })) {
            var transport = SocketHttpTransport.connect("127.0.0.1", peer.port(), CONNECT, READ);
            var buffer = ByteBuffer.allocate(16);
            int n = transport.receiveWithTimeout(buffer, 300, TimeUnit.MILLISECONDS);
            assertThat(n).isEqualTo(-1);
            assertThat(transport.isOpen()).isTrue();
            assertThat(transport.hasReachedEof()).isFalse();
            transport.close();
        }
    }

    @Test
    void testPeerCloseIsEof() throws Exception {
        try (var peer = startPeer(client -> {
            try {
                client.getOutputStream().write("bye".getBytes());
                client.getOutputStream().flush();
                client.close(); // the peer closes — clean EOF after the bytes
            } catch (IOException ignored) {
                // closed
            }
        })) {
            var transport = SocketHttpTransport.connect("127.0.0.1", peer.port(), CONNECT, READ);
            var buffer = ByteBuffer.allocate(16);
            int n = transport.receiveWithTimeout(buffer, 3000, TimeUnit.MILLISECONDS);
            assertThat(n).isEqualTo(3);
            buffer.flip();
            var bytes = new byte[n];
            buffer.get(bytes);
            assertThat(new String(bytes)).isEqualTo("bye");

            buffer.clear(); // the read fills the buffer — reset it for the next call
            n = transport.receiveWithTimeout(buffer, 3000, TimeUnit.MILLISECONDS);
            assertThat(n).isEqualTo(-1);
            assertThat(transport.hasReachedEof()).isTrue();
            assertThat(transport.isOpen()).isFalse();
            transport.close();
        }
    }

    @Test
    void testConnectToClosedPortFails() {
        try (var closed = new ServerSocket()) {
            closed.setReuseAddress(true);
            closed.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = closed.getLocalPort();
            closed.close();

            assertThatThrownBy(() ->
                    SocketHttpTransport.connect("127.0.0.1", port, CONNECT, READ))
                    .isInstanceOf(IOException.class);
        } catch (IOException e) {
            throw new AssertionError("test setup failed", e);
        }
    }

    @Test
    void testCloseIsIdempotentAndClosesTheSocket() throws Exception {
        try (var peer = startPeer(client -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
                // peer torn down
            }
        })) {
            var transport = SocketHttpTransport.connect("127.0.0.1", peer.port(), CONNECT, READ);
            transport.close();
            transport.close();
            assertThat(transport.isOpen()).isFalse();

            var buffer = ByteBuffer.allocate(16);
            assertThat(transport.receiveWithTimeout(buffer, 100, TimeUnit.MILLISECONDS))
                    .isEqualTo(-1);
        }
    }

    @Test
    void testSendWritesAllBytesAcrossChunkBoundary() throws Exception {
        try (var peer = startPeer(client -> {
            try {
                var in = client.getInputStream();
                var out = client.getOutputStream();
                var all = new java.io.ByteArrayOutputStream();
                var chunk = new byte[8192];
                int n;
                // Read exactly the 200 KB the client sends (the count check
                // BEFORE the read — a stale count would issue one extra
                // blocking read that never arrives, deadlocking the peer).
                int total = 0;
                while (total < 200_000 && (n = in.read(chunk)) != -1) {
                    all.write(chunk, 0, n);
                    total += n;
                }
                out.write(all.toByteArray(), 0, Math.min(16, all.size()));
                out.flush();
                client.close();
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var transport = SocketHttpTransport.connect("127.0.0.1", peer.port(), CONNECT, READ);
            var payload = new byte[200_000]; // crosses the 64 KiB send chunk
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (i % 251);
            }
            transport.send(ByteBuffer.wrap(payload));

            var buffer = ByteBuffer.allocate(16);
            int n = transport.receiveWithTimeout(buffer, 2000, TimeUnit.MILLISECONDS);
            assertThat(n).isEqualTo(16);
            transport.close();
        }
    }
}
