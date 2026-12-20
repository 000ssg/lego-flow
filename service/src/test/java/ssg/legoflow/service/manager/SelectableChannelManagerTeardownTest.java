package ssg.legoflow.service.manager;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import static org.assertj.core.api.Assertions.*;

/**
 * Deterministic coverage of the manager-LEVEL TEARDOWN loops of
 * {@link SelectableChannelManager#close()} — the auxiliary channel and
 * auxiliary SERVER channel cleanup that runs when the manager is closed
 * while per-transfer channels are still registered (dual-channel protocols
 * such as FTP register a data channel / passive listener per transfer; the
 * primary unregister removes the shared pipeline entry, so the teardown
 * order is unregister-primary-then-close is NOT guaranteed at manager close).
 *
 * <p>The existing auxiliary-channel suite unregisters everything before
 * {@code close()}, so these loops never executed; here the channels are
 * deliberately left registered — the covered lines are identical on every
 * run (the coverage-variance pin convention — doc/plans/coverage/
 * WIP_COVERAGE.md).
 */
class SelectableChannelManagerTeardownTest {

    private final ServiceContext ctx = new DefaultServiceContext(ServiceUser.anonymous());

    /**
     * A primary channel, an auxiliary connectable channel, and an auxiliary
     * server channel are all registered and NONE is unregistered;
     * {@code close()} must close every one of them (all four teardown loops).
     */
    @Test
    void closeClosesAllRegisteredChannelsWithoutUnregister() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var service = new DummyService("teardown-test");
        manager.register(service);

        // the data channels are CONNECTED (TcpDataChannel.isOpen() requires
        // the underlying socket to be connected) so the teardown loops have
        // live selection keys to cancel and open channels to close
        var listener = new ServerSocket(0);
        int port = listener.getLocalPort();
        var primary = new TcpDataChannel(connectTo(port));
        manager.registerChannel(service, primary);

        var auxiliary = new TcpDataChannel(connectTo(port));
        manager.registerAuxiliaryChannel(service, auxiliary, null);

        var auxiliaryListener = new ServerDataChannel(boundListener());
        manager.registerAuxiliaryServerChannel(service, auxiliaryListener);

        assertThat(primary.isOpen()).isTrue();
        assertThat(auxiliary.isOpen()).isTrue();
        assertThat(auxiliaryListener.isOpen()).isTrue();

        manager.close();

        assertThat(primary.isOpen()).isFalse();
        assertThat(auxiliary.isOpen()).isFalse();
        assertThat(auxiliaryListener.isOpen()).isFalse();
        assertThat(manager.isEventLoopRunning()).isFalse();
        listener.close();
    }

    /**
     * Teardown while the event loop is RUNNING with live channels registered:
     * the loop stops first (the selector wakeup path), then the channels are
     * closed — the order {@code close()} documents.
     */
    @Test
    void closeWhileEventLoopRunning() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var service = new DummyService("teardown-running-test");
        manager.register(service);

        // a connected pair so the channels have real selection keys
        var serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        var clientChannel = new TcpDataChannel(openSocketChannel());
        manager.registerChannel(service, clientChannel);
        clientChannel.getSocketChannel().connect(new InetSocketAddress("127.0.0.1", port));

        manager.startEventLoop();
        assertThat(manager.isEventLoopRunning()).isTrue();

        manager.close();

        assertThat(manager.isEventLoopRunning()).isFalse();
        assertThat(clientChannel.isOpen()).isFalse();
        serverSocket.close();
    }

    private static SocketChannel openSocketChannel() {
        try {
            var ch = SocketChannel.open();
            ch.configureBlocking(false);
            return ch;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Connect in BLOCKING mode (synchronous, deterministic completion — a
     * non-blocking connect can still be pending when it returns and a
     * single finishConnect() may not complete it), then switch the channel
     * to non-blocking for the manager.
     */
    private static SocketChannel connectTo(int port) {
        try {
            var ch = SocketChannel.open(); // blocking by default
            ch.connect(new InetSocketAddress("127.0.0.1", port));
            ch.configureBlocking(false);
            return ch;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static ServerSocketChannel boundListener() throws IOException {
        var ssc = ServerSocketChannel.open();
        ssc.bind(new InetSocketAddress("127.0.0.1", 0));
        ssc.configureBlocking(false);
        return ssc;
    }

    static class DummyService extends AbstractService<java.nio.ByteBuffer, java.nio.ByteBuffer> {
        DummyService(String name) {
            super(java.nio.ByteBuffer.class, java.nio.ByteBuffer.class, new ServiceDescriptor(name, "teardown pin test"));
        }

        @Override
        protected java.nio.ByteBuffer[] convertToOutput(Context ctx, java.nio.ByteBuffer... input) { return input; }

        @Override
        protected java.nio.ByteBuffer[] convertToInput(Context ctx, java.nio.ByteBuffer... output) { return output; }
    }
}
