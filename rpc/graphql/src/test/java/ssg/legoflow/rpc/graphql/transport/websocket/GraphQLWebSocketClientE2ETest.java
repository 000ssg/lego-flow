package ssg.legoflow.rpc.graphql.transport.websocket;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.rpc.graphql.execution.ExecutionResult;
import ssg.legoflow.rpc.graphql.transport.JsonCodec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;

/**
 * Wire tests for {@link GraphQLWebSocketClient}: a minimal scripted
 * RFC 6455 server (raw socket, self-started on loopback) performs the
 * 101 handshake and exchanges unmasked text frames, while the client
 * speaks the full graphql-transport-ws protocol through the JDK
 * WebSocket. Each test scripts its own server behavior: connection
 * handshake, next/complete delivery, error delivery, subscription +
 * unsubscribe, ping/pong, and the close handshake in both directions.
 *
 * <p>Load-tolerance scale (D-31/D-38): the positive-path detectors (the
 * subscription-event latch, the client→server close-frame latch) run
 * 30 s — a healthy loopback exchange is sub-millisecond, but whole-JVM
 * stalls under full-graph CI load outlast the 10 s budgets they
 * originally carried (CI run 132288014536). The post-teardown
 * connected-state poll is a CLIENT-side detector (the JDK client's close
 * handling is what must complete) and runs the 90 s client-side scale
 * (D-38/D-39: CI run 132651145794, part c — the 51-module/4-core
 * heaviest pipeline regime — stalled the client's close-frame/FIN
 * processing past the 30 s poll). The client's ack→CONNECTED transition
 * is a CAS, so an onClose landing between the ack and {@code connect()}
 * resume wins instead of being overwritten (CI run 133043885755) — the
 * poll then returns immediately and only guards a genuine stall of the
 * JDK close processing. The class backstop (150 s) outlasts a single
 * stall regime; {@code execute()} waits 30 s internally.
 */
@Timeout(150)
class GraphQLWebSocketClientE2ETest {

    /** Minimal loopback WebSocket server: handshake + text frames only. */
    private static final class MiniWsServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final BiConsumer<Map<String, Object>, Consumer<String>> messageHandler;
        private final CountDownLatch closeFrameSeen = new CountDownLatch(1);
        private volatile boolean running = true;
        private volatile Socket clientSocket;
        private volatile OutputStream out;
        private final Thread thread;

        MiniWsServer(BiConsumer<Map<String, Object>, Consumer<String>> messageHandler) throws IOException {
            this.messageHandler = messageHandler;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            this.thread = Thread.ofVirtual().start(this::serve);
        }

        int port() { return serverSocket.getLocalPort(); }

        void stop() {
            running = false;
            try { serverSocket.close(); } catch (IOException ignored) { }
            var cs = clientSocket;
            if (cs != null) { try { cs.close(); } catch (IOException ignored) { } }
        }

        private void serve() {
            try (var socket = serverSocket.accept()) {
                clientSocket = socket;
                var in = socket.getInputStream();
                out = socket.getOutputStream();
                handshake(in, out);
                while (running) {
                    int b1 = in.read();
                    int b2 = in.read();
                    if (b1 < 0 || b2 < 0) break;
                    int opcode = b1 & 0x0F;
                    boolean masked = (b2 & 0x80) != 0;
                    long len = b2 & 0x7F;
                    if (len == 126) len = readInt16(in);
                    else if (len == 127) {
                        byte[] ext = readFully(in, 8);
                        len = 0;
                        for (byte x : ext) len = (len << 8) | (x & 0xFFL);
                    }
                    byte[] mask = masked ? readFully(in, 4) : null;
                    byte[] payload = readFully(in, (int) len);
                    if (mask != null) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                    }
                    switch (opcode) {
                        case 1 -> messageHandler.accept(
                                JsonCodec.decodeObject(new String(payload, StandardCharsets.UTF_8)),
                                this::sendText);
                        case 8 -> {
                            closeFrameSeen.countDown();
                            sendCloseFrame(1000, "bye");
                            running = false;
                        }
                        default -> { /* ping etc. — ignore */ }
                    }
                }
            } catch (Exception e) {
                // client went away (or the SHA-1 handshake digest failed)
            }
        }

        private void handshake(InputStream in, OutputStream out) throws IOException, java.security.NoSuchAlgorithmException {
            var header = new StringBuilder();
            int b;
            while ((b = in.read()) != -1) {
                header.append((char) b);
                if (header.length() > 8 && header.substring(header.length() - 4).equals("\r\n\r\n")) break;
            }
            String key = null;
            for (String line : header.toString().split("\r\n")) {
                if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                    key = line.substring(line.indexOf(':') + 1).trim();
                }
            }
            assertThat(key).isNotNull();
            byte[] accept = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            var response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(accept) + "\r\n"
                    + "Sec-WebSocket-Protocol: graphql-transport-ws\r\n"
                    + "\r\n";
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private synchronized void sendText(String text) {
            try {
                var os = out;
                if (os == null) return;
                byte[] payload = text.getBytes(StandardCharsets.UTF_8);
                var header = new byte[2 + (payload.length > 125 ? 2 : 0)];
                header[0] = (byte) 0x81; // FIN + text
                if (payload.length <= 125) {
                    header[1] = (byte) payload.length; // unmasked: no mask bit
                } else {
                    header[1] = 126;
                    header[2] = (byte) (payload.length >> 8);
                    header[3] = (byte) payload.length;
                }
                os.write(header);
                os.write(payload);
                os.flush();
            } catch (IOException ignored) { }
        }

        void sendCloseFrame(int code, String reason) {
            try {
                var os = out;
                if (os == null) return;
                byte[] reasonBytes = reason.getBytes(StandardCharsets.UTF_8);
                os.write(new byte[]{(byte) 0x88, (byte) (2 | reasonBytes.length),
                        (byte) (code >> 8), (byte) code});
                os.write(reasonBytes);
                os.flush();
            } catch (IOException ignored) { }
        }

        private static long readInt16(InputStream in) throws IOException {
            byte[] b = readFully(in, 2);
            return ((b[0] & 0xFFL) << 8) | (b[1] & 0xFFL);
        }

        private static byte[] readFully(InputStream in, int n) throws IOException {
            byte[] buf = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(buf, off, n - off);
                if (r < 0) throw new IOException("short read");
                off += r;
            }
            return buf;
        }

        @Override
        public void close() throws Exception { stop(); }
    }

    // ---- tests ----

    @Test
    void connectHandshakeThenExecuteDeliversNextAndComplete() throws Exception {
        try (var server = new MiniWsServer((msg, send) -> {
            var type = (String) msg.get("type");
            if ("connection_init".equals(type)) {
                send.accept("{\"type\":\"connection_ack\"}");
                send.accept("{\"type\":\"pong\"}"); // client must ignore pong
            } else if ("subscribe".equals(type)) {
                var id = (String) msg.get("id");
                send.accept("{\"id\":\"" + id + "\",\"type\":\"next\",\"payload\":{\"data\":{\"value\":42}}}");
                send.accept("{\"id\":\"" + id + "\",\"type\":\"complete\"}");
            }
        })) {
            try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + server.port())) {
                client.connect();
                assertThat(client.isConnected()).isTrue();
                assertThat(client.name()).isEqualTo("websocket");

                var result = client.execute("{ value }", null, null);
                assertThat(result.hasErrors()).isFalse();
                @SuppressWarnings("unchecked")
                var data = (Map<String, Object>) result.getData();
                assertThat(data).containsEntry("value", 42);
            }
        }
    }

    @Test
    void subscribeReceivesEventsAndUnsubscribes() throws Exception {
        try (var server = new MiniWsServer((msg, send) -> {
            var type = (String) msg.get("type");
            if ("connection_init".equals(type)) {
                send.accept("{\"type\":\"connection_ack\"}");
            } else if ("subscribe".equals(type)) {
                var id = (String) msg.get("id");
                send.accept("{\"id\":\"" + id + "\",\"type\":\"next\",\"payload\":{\"data\":{\"event\":\"e1\"}}}");
            } else if ("complete".equals(type)) {
                send.accept("{\"id\":\"" + msg.get("id") + "\",\"type\":\"complete\"}");
            }
        })) {
            try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + server.port())) {
                client.connect();
                var latch = new CountDownLatch(1);
                var last = new AtomicReference<ExecutionResult>();
                var id = client.subscribe("subscription { event }", null, null, r -> {
                    last.set(r);
                    latch.countDown();
                });
                assertThat(id).isNotBlank();

                // 30 s scale (D-38): positive-path receive latch must outlast a whole-JVM stall.
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
                @SuppressWarnings("unchecked")
                var data = (Map<String, Object>) last.get().getData();
                assertThat(data).containsEntry("event", "e1");

                client.unsubscribe(id); // client sends complete; server echoes it
            }
        }
    }

    @Test
    void serverErrorCompletesExecuteWithError() throws Exception {
        try (var server = new MiniWsServer((msg, send) -> {
            var type = (String) msg.get("type");
            if ("connection_init".equals(type)) {
                send.accept("{\"type\":\"connection_ack\"}");
            } else if ("subscribe".equals(type)) {
                var id = (String) msg.get("id");
                send.accept("{\"id\":\"" + id + "\",\"type\":\"error\",\"payload\":[{\"message\":\"sub-failed\"}]}");
            }
        })) {
            try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + server.port())) {
                client.connect();
                var result = client.execute("{ nope }", null, null);
                assertThat(result.hasErrors()).isTrue();
                assertThat(result.getErrors().get(0).message()).isEqualTo("sub-failed");
            }
        }
    }

    @Test
    void clientCloseSendsCloseFrame() throws Exception {
        try (var server = new MiniWsServer((msg, send) -> {
            if ("connection_init".equals(msg.get("type"))) {
                send.accept("{\"type\":\"connection_ack\"}");
            }
        })) {
            try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + server.port())) {
                client.connect();
                client.close();
                // 30 s scale (D-38): the server's read loop also needs CPU under a stall.
                assertThat(server.closeFrameSeen.await(30, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void serverSideCloseMarksClientDisconnected() throws Exception {
        // The script lambda is created before `server` is definitely
        // assigned, so it reaches the instance through a reference cell.
        var cell = new java.util.concurrent.atomic.AtomicReference<MiniWsServer>();
        MiniWsServer server = new MiniWsServer((msg, send) -> {
            if ("connection_init".equals(msg.get("type"))) {
                send.accept("{\"type\":\"connection_ack\"}");
                // Server-initiated close: a proper RFC 6455 close frame
                // (not a bare TCP close, which some stacks swallow without
                // firing the client's onClose) followed by socket teardown.
                new Thread(() -> {
                    cell.get().sendCloseFrame(1000, "bye");
                    try { Thread.sleep(100); } catch (InterruptedException ignored) { }
                    cell.get().stop();
                }).start();
            }
        });
        cell.set(server);
        try (server) {
            try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + server.port())) {
                client.connect(); // returns only after connection_ack — was connected
                // server close frame + socket teardown: the JDK client fires onClose.
                // 90 s client-side scale (D-38/D-39): the poll waits on the JDK
                // client's close processing, which under the heaviest CI regime
                // (132651145794, part c: 51 modules / 4 cores / 4 workers) stalled
                // past the 30 s poll the test carried since 132288014536. The
                // client's ack→CONNECTED is a CAS, so an onClose landing between
                // the ack and connect()'s resume wins (133043885755) and this
                // poll returns immediately in that case.
                awaitUntil(() -> !client.isConnected(), 90, TimeUnit.SECONDS);
                assertThat(client.isConnected()).isFalse();
            }
        }
    }

    @Test
    void connectToUnreachableServerFails() {
        int closedPort;
        try (var probe = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            closedPort = probe.getLocalPort();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        try (var client = new GraphQLWebSocketClient("ws://127.0.0.1:" + closedPort)) {
            assertThatThrownBy(client::connect).isInstanceOf(Exception.class);
        }
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition,
                                   long timeout, TimeUnit unit) throws InterruptedException {
        var deadline = System.nanoTime() + unit.toNanos(timeout);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) return;
            Thread.sleep(20);
        }
    }
}
