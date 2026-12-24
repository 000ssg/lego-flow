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

    /**
     * The D-38 30 s scale as the OVERALL read deadline for positive-path
     * tests: this suite runs in a CI part worker under the documented
     * 5–15 s dispatch regime, and a budget shorter than the regime
     * fails under load instead of detecting a hang. The per-read slice
     * stays a short kernel-timer quantum; quiet reads retry inside the
     * deadline.
     */
    private static final long BUDGET_MS = 30_000;
    private static final long SLICE_MS = 1_000;

    /**
     * Bounded collect loop: reads until {@code done} holds, the deadline
     * outlasting the load regime; a quiet read (timeout while open)
     * retries, only EOF terminates early (returns {@code null}).
     */
    private static byte[] collect(SocketHttpTransport transport,
                                  java.util.function.IntPredicate done) throws IOException {
        var buffer = ByteBuffer.allocate(16);
        var out = new java.io.ByteArrayOutputStream();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUDGET_MS);
        while (System.nanoTime() < deadline) {
            buffer.clear();
            int n = transport.receiveWithTimeout(buffer, SLICE_MS, TimeUnit.MILLISECONDS);
            if (n == -1) {
                if (transport.hasReachedEof()) {
                    return null;
                }
                continue; // quiet read — the peer is starved, retry within the budget
            }
            buffer.flip();
            var bytes = new byte[n];
            buffer.get(bytes);
            out.write(bytes, 0, n);
            if (done.test(out.size())) {
                return out.toByteArray();
            }
        }
        throw new AssertionError("read did not complete within " + BUDGET_MS
                + " ms (collected " + out.size() + " bytes)");
    }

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

            // The peer sends "hello" and '!' in separate writes — collect
            // them under the bounded loop (a 300 ms one-shot read read a
            // starved peer as a lost response under CI load).
            var got = collect(transport, size -> size >= 6);
            assertThat(got).isNotNull();
            assertThat(new String(got, java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("hello!");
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
            var got = collect(transport, size -> size >= 3);
            assertThat(got).isNotNull();
            assertThat(new String(got, java.nio.charset.StandardCharsets.UTF_8)).startsWith("bye");

            // The peer closed after the bytes — the next read reaches EOF
            // (quiet reads while the FIN is in flight retry inside the
            // budget instead of reading as a quiet -1).
            assertThat(collect(transport, size -> false)).isNull();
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

            var got = collect(transport, size -> size >= 16);
            assertThat(got).isNotNull();
            assertThat(got.length).isEqualTo(16);
            transport.close();
        }
    }
}
