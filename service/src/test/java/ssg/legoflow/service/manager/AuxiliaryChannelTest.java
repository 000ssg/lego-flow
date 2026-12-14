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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Auxiliary-channel registration for dual-channel protocols (enforce_dpdf
 * Phase 4 — FTP opens one control channel plus a per-transfer data
 * channel; the data channels are auxiliary: they share the owner
 * service's pipeline without occupying its 1:1 primary slots).
 */
@Timeout(30)
class AuxiliaryChannelTest {

    private SelectableChannelManager manager;
    private TestService service;

    @BeforeEach
    void setUp() {
        manager = new SelectableChannelManager(new DefaultServiceContext(ServiceUser.anonymous()), 8192, 50);
        service = new TestService();
        manager.startEventLoop();
    }

    @AfterEach
    void tearDown() {
        if (manager != null) manager.close();
    }

    /** Handler that latches on the first connect of a channel it is told to watch. */
    private static final class ConnectLatchHandler implements ChannelHandler {
        private final CountDownLatch connect = new CountDownLatch(1);
        private final AtomicReference<DataChannel> connected = new AtomicReference<>();

        @Override
        public void onConnect(DataChannel channel) {
            connected.compareAndSet(null, channel);
            connect.countDown();
        }

        @Override
        public void onRead(DataChannel channel, ByteBuffer data) {
            // Not under test.
        }

        @Override
        public void onWrite(DataChannel channel) {
            // Not under test.
        }

        @Override
        public void onDisconnect(DataChannel channel) {
            // Not under test.
        }

        @Override
        public void onError(DataChannel channel, Throwable cause) {
            // Not under test.
        }

        boolean awaitConnect() throws InterruptedException {
            return connect.await(10, TimeUnit.SECONDS);
        }

        DataChannel connected() {
            return connected.get();
        }
    }

    @Test
    void testAuxiliaryConnectableChannel() throws Exception {
        var server = new ServerSocket(0);
        int port = server.getLocalPort();
        var handler = new ConnectLatchHandler();
        try {
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var channel = new TcpDataChannel(socketChannel);
            manager.registerAuxiliaryChannel(service, channel, handler);
            // The owner's PRIMARY slot must stay free (the 1:1 maps are untouched).
            assertThat(manager.getChannel(service)).isNull();
            assertThat(manager.getServerChannel(service)).isNull();

            socketChannel.connect(new InetSocketAddress("127.0.0.1", port));
            var accepted = server.accept();

            assertThat(handler.awaitConnect()).as("auxiliary channel connected").isTrue();
            assertThat(handler.connected()).isSameAs(channel);

            manager.unregisterAuxiliaryChannel(service, channel);
            assertThat(channel.isOpen()).isFalse();
            accepted.close();
        } finally {
            server.close();
        }
    }

    @Test
    void testAuxiliaryServerChannel() throws Exception {
        var ssc = ServerSocketChannel.open();
        ssc.bind(new InetSocketAddress("127.0.0.1", 0));
        ssc.configureBlocking(false);
        var serverChannel = new ServerDataChannel(ssc);
        var handler = new ConnectLatchHandler();
        try {
            int port = ((InetSocketAddress) ssc.getLocalAddress()).getPort();
            // The handler rides the owner's pipeline (the production
            // pattern — registerAuxiliaryServerChannel creates the
            // pipeline entry and registers the listener, the service
            // adds its handler once).
            manager.registerAuxiliaryServerChannel(service, serverChannel);
            manager.getChannelPipeline(service).addLast(handler);
            // Primary slots still free.
            assertThat(manager.getChannel(service)).isNull();
            assertThat(manager.getServerChannel(service)).isNull();

            // The accepted data client is fired on the owner's pipeline.
            try (var client = new Socket("127.0.0.1", port)) {
                assertThat(handler.awaitConnect()).as("accepted data client connected").isTrue();
                var accepted = handler.connected();
                assertThat(accepted).isNotNull();
                assertThat(accepted).isNotSameAs(serverChannel);
            }

            manager.unregisterAuxiliaryServerChannel(service, serverChannel);
            assertThat(serverChannel.isOpen()).isFalse();
        } finally {
            serverChannel.close();
        }
    }

    /** Two auxiliaries at once — per-transfer channels must not collide. */
    @Test
    void testTwoAuxiliaryServerChannels() throws Exception {
        var handlers = new ConnectLatchHandler[2];
        var channels = new ServerDataChannel[2];
        var ports = new int[2];
        var clients = new Socket[2];
        for (int i = 0; i < 2; i++) {
            var ssc = ServerSocketChannel.open();
            ssc.bind(new InetSocketAddress("127.0.0.1", 0));
            ssc.configureBlocking(false);
            channels[i] = new ServerDataChannel(ssc);
            ports[i] = ((InetSocketAddress) ssc.getLocalAddress()).getPort();
            handlers[i] = new ConnectLatchHandler();
            manager.registerAuxiliaryServerChannel(service, channels[i]);
            manager.getChannelPipeline(service).addLast(handlers[i]);
        }
        try {
            for (int i = 0; i < 2; i++) {
                clients[i] = new Socket("127.0.0.1", ports[i]);
            }
            for (int i = 0; i < 2; i++) {
                assertThat(handlers[i].awaitConnect()).as("auxiliary " + i + " accepted a client").isTrue();
                assertThat(handlers[i].connected()).isNotNull();
            }
        } finally {
            for (var c : clients) {
                if (c != null) c.close();
            }
            for (var ch : channels) {
                if (ch != null) {
                    manager.unregisterAuxiliaryServerChannel(service, ch);
                    ch.close();
                }
            }
        }
    }

    static class TestService extends AbstractService<ByteBuffer, ByteBuffer> {
        TestService() {
            super(ByteBuffer.class, ByteBuffer.class,
                    new ServiceDescriptor("auxiliary-channel-test", "auxiliary channel test"));
        }

        @Override
        protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
            return input;
        }

        @Override
        protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
            return output;
        }
    }
}
