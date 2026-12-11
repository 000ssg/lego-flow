package ssg.legoflow.service.channel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Loopback E2E for the production TLS pipeline transport: two
 * {@link SslPipelineByteTransport}s over socket channels, driven by
 * manual pumps (read → onRead → onWrite) the way the selector thread
 * would — no production selector in the rig. Covers the handshake
 * (client hello via sendHandshakeOutput, flushHandshake gate,
 * handshakeComplete latch on both sides), the plaintext round-trip in
 * both directions, the send-before-handshake programming error, the
 * flush timeout against a silent peer, and the TLS failure surface
 * (garbage record → latched failure → onRead/send throw).
 */
class SslPipelineByteTransportTest {

    /** SocketChannel as a DataChannel (no selection key — registerOps is a no-op). */
    static final class ChannelWrapper implements DataChannel {
        final SocketChannel socket;
        ChannelWrapper(SocketChannel socket) { this.socket = socket; }
        @Override public int read(ByteBuffer buffer) throws IOException { return socket.read(buffer); }
        @Override public int write(ByteBuffer buffer) throws IOException { return socket.write(buffer); }
        @Override public boolean isOpen() { return socket.isOpen(); }
        @Override public SelectionKey getSelectionKey() { return null; }
        @Override public void close() throws IOException { socket.close(); }
    }

    /** One side of the rig: transport + the pump that drives it. */
    static final class Side {
        final SocketChannel socket;
        final DataChannel channel;
        final SslByteFilter filter;
        final SslPipelineByteTransport transport;
        final List<Throwable> errors = new ArrayList<>();
        Thread pump;

        Side(SocketChannel socket, SslByteFilter filter) {
            this.socket = socket;
            this.channel = new ChannelWrapper(socket);
            this.filter = filter;
            this.transport = new SslPipelineByteTransport(channel, filter);
        }

        void startPump() {
            pump = Thread.ofVirtual().start(() -> {
                var buf = ByteBuffer.allocate(65536);
                while (transport.isOpen() && socket.isOpen()) {
                    try {
                        buf.clear();
                        // Non-blocking read: a blocking read here would park
                        // BOTH pumps on an empty socket before either ever
                        // ran onWrite, so the client hello would never leave
                        // and the handshake gate would time out.
                        int n = socket.read(buf);
                        if (n < 0) { transport.markEof(); break; }
                        if (n > 0) {
                            buf.flip();
                            transport.onRead(channel, buf);
                        }
                        transport.onWrite(channel);
                        if (n == 0) java.util.concurrent.locks.LockSupport.parkNanos(100_000);
                    } catch (IOException e) {
                        break;
                    } catch (RuntimeException e) {
                        errors.add(e);
                        break;
                    }
                }
            });
        }

        String readPlaintext(String expected) {
            var out = new byte[expected.length()];
            int n = transport.receiveWithTimeout(ByteBuffer.wrap(out), 5, TimeUnit.SECONDS);
            assertThat(n).as("receive plaintext (%s)", expected).isEqualTo(expected.length());
            return new String(out);
        }
    }

    private ServerSocketChannel server;
    private Side client;
    private Side serverSide;

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.transport.close();
            if (client.pump != null) client.pump.join(5000);
        }
        if (serverSide != null) {
            serverSide.transport.close();
            if (serverSide.pump != null) serverSide.pump.join(5000);
        }
        if (server != null) server.close();
    }

    private Side[] startTlsPair() throws IOException {
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        var clientSocket = SocketChannel.open();
        clientSocket.configureBlocking(false);
        clientSocket.connect(server.getLocalAddress());
        while (!clientSocket.finishConnect()) {
            java.util.concurrent.locks.LockSupport.parkNanos(100_000);
        }
        var accepted = server.accept();
        accepted.configureBlocking(false);

        var ctx = TestSsl.context();
        var clientFilter = new SslByteFilter(ctx.createSSLEngine(), true);
        var serverFilter = new SslByteFilter(ctx.createSSLEngine(), false);
        client = new Side(clientSocket, clientFilter);
        serverSide = new Side(accepted, serverFilter);

        // The client hello (the only output before the gate opens) goes
        // through sendHandshakeOutput; the pumps carry it from here.
        for (var buf : client.filter.drainWrap()) {
            client.transport.sendHandshakeOutput(buf);
        }
        client.startPump();
        serverSide.startPump();
        return new Side[]{client, serverSide};
    }

    @Test
    void handshakeCompletesAndPlaintextRoundTripsBothWays() throws Exception {
        startTlsPair();

        assertThat(client.transport.flushHandshake(5, TimeUnit.SECONDS))
                .as("client handshake gate").isTrue();
        assertThat(client.transport.handshakeComplete()).isTrue();
        assertThat(serverSide.transport.flushHandshake(5, TimeUnit.SECONDS))
                .as("server handshake gate").isTrue();
        assertThat(serverSide.transport.handshakeComplete()).isTrue();

        client.transport.send(ByteBuffer.wrap("hello".getBytes()));
        assertThat(serverSide.readPlaintext("hello")).isEqualTo("hello");

        serverSide.transport.send(ByteBuffer.wrap("world!".getBytes()));
        assertThat(client.readPlaintext("world!")).isEqualTo("world!");
    }

    @Test
    void sendBeforeHandshakeCompletionThrows() throws Exception {
        // A standalone client whose peer never answers: the handshake
        // cannot finish, so the send gate must stay shut.
        var standalone = new Side(SocketChannel.open(), new SslByteFilter(TestSsl.context().createSSLEngine(), true));
        assertThatCode(() -> standalone.transport.send(ByteBuffer.wrap(new byte[]{1})))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("handshake");
        standalone.transport.close();
    }

    @Test
    void flushHandshakeTimesOutAgainstASilentPeer() throws Exception {
        // A plain TCP peer that accepts and stays silent: the hello goes
        // out, no flight comes back, the gate times out (no TLS failure).
        var plain = new ServerSocket(0);
        var sock = new Socket("127.0.0.1", plain.getLocalPort());
        plain.accept();
        var sc = SocketChannel.open();
        sc.connect(new InetSocketAddress("127.0.0.1", plain.getLocalPort()));
        var wrapper = new ChannelWrapper(sc);
        var filter = new SslByteFilter(TestSsl.context().createSSLEngine(), true);
        var transport = new SslPipelineByteTransport(wrapper, filter);
        for (var buf : filter.drainWrap()) {
            transport.sendHandshakeOutput(buf);
        }
        // Write the hello so it is not just queued.
        transport.onWrite(wrapper);

        boolean ok = transport.flushHandshake(1, TimeUnit.SECONDS);
        assertThat(ok).as("a silent peer fails the gate on the budget").isFalse();
        assertThat(filter.failure()).as("silence is not a TLS failure").isNull();
        transport.close();
        sc.close();
        sock.close();
        plain.close();
    }

    @Test
    void garbageRecordLatchesFailureAndSurfacesOnOnRead() throws Exception {
        startTlsPair();
        // Let the handshake progress, then feed the server side a record
        // whose content type (0x7F) no protocol accepts.
        assertThat(serverSide.transport.flushHandshake(5, TimeUnit.SECONDS)).isTrue();
        var garbage = ByteBuffer.wrap(new byte[]{0x16, 0x03, 0x03, 0x00, 0x02, 0x7F, 0x00});
        assertThatThrownBy(() -> serverSide.transport.onRead(serverSide.channel, garbage))
                .isInstanceOf(RuntimeException.class);
        assertThat(serverSide.transport.filter().failure()).isNotNull();
    }

    @Test
    void sendAfterLatchedFailureThrows() throws Exception {
        startTlsPair();
        assertThat(serverSide.transport.flushHandshake(5, TimeUnit.SECONDS)).isTrue();
        var garbage = ByteBuffer.wrap(new byte[]{0x16, 0x03, 0x03, 0x00, 0x02, 0x7F, 0x00});
        assertThatThrownBy(() -> serverSide.transport.onRead(serverSide.channel, garbage))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> serverSide.transport.send(ByteBuffer.wrap(new byte[]{1})))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TLS");
    }
}
