package ssg.legoflow.service.manager;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Deterministic coverage of the SELECTOR-DRIVEN SERVER CHANNEL path of
 * {@link SelectableChannelManager} — the {@code registerServerChannel} /
 * accept / {@code unregisterServerChannel} lifecycle that the protocol
 * server services (smtp, redis, mysql, ...) wire in their
 * {@code doConnect}, but which the module's own E2E never drives.
 *
 * <p>Every event here is state-driven (a real loopback connection, an EOF,
 * an interest-ops update) — no wall-clock branch is left to the scheduler,
 * so the covered-line set is identical on every run (the coverage-variance
 * pin convention — see doc/plans/coverage/WIP_COVERAGE.md).
 */
class SelectableChannelManagerServerChannelTest {

    private final ServiceContext ctx = new DefaultServiceContext(ServiceUser.anonymous());
    private final SelectableChannelManager manager = new SelectableChannelManager(ctx);

    @AfterEach
    void tearDown() {
        manager.close();
    }

    /**
     * The full server lifecycle through the manager's selector: bind +
     * {@code registerServerChannel} → a real client connects → the selector
     * accepts and fires CONNECT on the service pipeline → client data is
     * read and fired → client EOF fires DISCONNECT →
     * {@code unregisterServerChannel} cancels the key and closes the
     * listener.
     */
    @Test
    void registerAcceptReadEofUnregister() throws Exception {
        var service = new DummyService("server-channel-test");
        var connectLatch = new CountDownLatch(1);
        var readLatch = new CountDownLatch(1);
        var disconnectLatch = new CountDownLatch(1);
        var received = new StringBuilder();

        ChannelHandler handler = new NoOpHandler() {
            @Override
            public void onConnect(DataChannel channel) { connectLatch.countDown(); }
            @Override
            public void onRead(DataChannel channel, ByteBuffer data) {
                var arr = new byte[data.remaining()];
                data.get(arr);
                synchronized (received) { received.append(new String(arr)); }
                readLatch.countDown();
            }
            @Override
            public void onDisconnect(DataChannel channel) { disconnectLatch.countDown(); }
        };

        // Production wiring (SmtpServerService.doConnect shape): bind,
        // non-blocking, ServerDataChannel, register, handler on the pipeline.
        var ssc = ServerSocketChannel.open();
        ssc.bind(new InetSocketAddress("127.0.0.1", 0));
        ssc.configureBlocking(false);
        var serverChannel = new ServerDataChannel(ssc);
        int port = ((InetSocketAddress) ssc.getLocalAddress()).getPort();

        manager.registerServerChannel(service, serverChannel);
        manager.getChannelPipeline(service).addLast(handler);
        assertThat(manager.getServerChannel(service)).isSameAs(serverChannel);
        var acceptKey = serverChannel.getSelectionKey();
        assertThat(acceptKey).isNotNull();
        assertThat(acceptKey.interestOps() & SelectionKey.OP_ACCEPT)
                .as("listener registered for OP_ACCEPT")
                .isNotZero();

        manager.startEventLoop();

        try (var client = new java.net.Socket("127.0.0.1", port)) {
            client.getOutputStream().write("ping".getBytes());
            client.getOutputStream().flush();

            assertThat(connectLatch.await(10, TimeUnit.SECONDS))
                    .as("selector accepted the client connection")
                    .isTrue();
            assertThat(readLatch.await(10, TimeUnit.SECONDS))
                    .as("client data was read and fired")
                    .isTrue();
            assertThat(received.toString()).contains("ping");

            client.close(); // client EOF -> manager's read returns -1 -> fireDisconnect
            assertThat(disconnectLatch.await(10, TimeUnit.SECONDS))
                    .as("client EOF fired DISCONNECT on the accepted channel")
                    .isTrue();
        }

        manager.unregisterServerChannel(service);
        assertThat(serverChannel.isOpen()).isFalse();
        assertThat(manager.getServerChannel(service)).isNull();
    }

    /**
     * {@code unregisterServerChannel} on a listener that never saw a client:
     * the key is cancelled, the channel closed, the maps emptied — and the
     * double-unregister is a clean no-op (the second call finds no channel).
     */
    @Test
    void unregisterClosesChannelAndIsIdempotent() throws Exception {
        var service = new DummyService("server-unregister-test");
        var ssc = ServerSocketChannel.open();
        ssc.bind(new InetSocketAddress("127.0.0.1", 0));
        ssc.configureBlocking(false);
        var serverChannel = new ServerDataChannel(ssc);
        manager.registerServerChannel(service, serverChannel);

        manager.unregisterServerChannel(service);
        assertThat(serverChannel.isOpen()).isFalse();
        assertThat(manager.getServerChannel(service)).isNull();

        // second call: no channel in the map — must not throw
        assertThatCode(() -> manager.unregisterServerChannel(service)).doesNotThrowAnyException();
    }

    /**
     * {@code close()} with a still-registered server channel: the manager
     * closes the listener itself (the serverChannelsByService teardown loop)
     * — the service branch never unregisters before a manager-level close.
     */
    @Test
    void closeClosesRegisteredServerChannel() throws Exception {
        var service = new DummyService("server-close-test");
        var ssc = ServerSocketChannel.open();
        ssc.bind(new InetSocketAddress("127.0.0.1", 0));
        ssc.configureBlocking(false);
        var serverChannel = new ServerDataChannel(ssc);
        var localManager = new SelectableChannelManager(ctx);
        localManager.registerServerChannel(service, serverChannel);
        assertThat(serverChannel.isOpen()).isTrue();

        localManager.close();
        assertThat(serverChannel.isOpen()).isFalse();
    }

    /**
     * {@code updateChannelOps} on a connected TCP channel: the interest set
     * is applied to the live selection key and the selector is woken — the
     * production transports call this to arm/disarm OP_WRITE.
     */
    @Test
    void updateChannelOpsAppliesInterestSet() throws Exception {
        var service = new DummyService("update-ops-test");
        var connectLatch = new CountDownLatch(1);
        ChannelHandler connectHandler = new NoOpHandler() {
            @Override
            public void onConnect(DataChannel channel) { connectLatch.countDown(); }
        };

        var serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        try {
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var channel = new TcpDataChannel(socketChannel);
            manager.registerChannel(service, channel, connectHandler);
            socketChannel.connect(new InetSocketAddress("127.0.0.1", port));
            manager.startEventLoop();

            assertThat(connectLatch.await(10, TimeUnit.SECONDS))
                    .as("client connected to the plain-socket listener")
                    .isTrue();
            var key = channel.getSelectionKey();
            assertThat(key.interestOps()).isEqualTo(SelectionKey.OP_READ | SelectionKey.OP_WRITE);

            // The pin: switch the interest set to read-only (the form a
            // transport uses when its outbound queue is empty).
            manager.updateChannelOps(service, SelectionKey.OP_READ);
            assertThat(key.interestOps()).isEqualTo(SelectionKey.OP_READ);

            manager.updateChannelOps(service, SelectionKey.OP_READ | SelectionKey.OP_WRITE);
            assertThat(key.interestOps()).isEqualTo(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
        } finally {
            serverSocket.close();
        }
    }

    /**
     * Registering a channel whose socket is already closed fails with
     * {@link java.io.UncheckedIOException} and leaves no stale map entries
     * (the registration rollback path — the {@code IOException} catch in
     * {@code registerChannel}).
     */
    @Test
    void registerOnClosedChannelRollsBack() throws Exception {
        var service = new DummyService("closed-channel-test");
        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        socketChannel.close();
        var channel = new TcpDataChannel(socketChannel);

        assertThatThrownBy(() -> manager.registerChannel(service, channel))
                .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(manager.getChannel(service)).isNull();
        assertThat(manager.getChannelPipeline(service)).isNull();
    }

    static SocketChannel plainOpenSocketChannel() {
        try {
            var ch = SocketChannel.open();
            ch.configureBlocking(false);
            return ch;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** All handlers no-op by default; tests override the events they assert. */
    abstract static class NoOpHandler implements ChannelHandler {
        @Override public void onRead(DataChannel channel, ByteBuffer data) {}
        @Override public void onWrite(DataChannel channel) {}
        @Override public void onConnect(DataChannel channel) {}
        @Override public void onDisconnect(DataChannel channel) {}
        @Override public void onError(DataChannel channel, Throwable cause) {}
    }

    static class DummyService extends AbstractService<ByteBuffer, ByteBuffer> {
        DummyService(String name) {
            super(ByteBuffer.class, ByteBuffer.class, new ServiceDescriptor(name, "server-channel pin test"));
        }

        @Override
        protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) { return input; }

        @Override
        protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return output; }
    }
}
