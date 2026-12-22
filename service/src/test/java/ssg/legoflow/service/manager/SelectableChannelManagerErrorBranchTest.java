package ssg.legoflow.service.manager;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/**
 * Deterministic coverage of the ERROR ARMS of
 * {@link SelectableChannelManager#dispatchKey(Object)} and the event loop —
 * the branches a healthy E2E run never crosses, and which a timing-loaded
 * CI run crosses only by chance (a flaked read deadline, a peer that dies
 * mid-exchange). Each arm is forced here by a definite state (a refused
 * port, an RST, a closed selector) instead of a wall-clock race, so the
 * covered-line set is identical on every run (the coverage-variance pin
 * convention — see doc/plans/coverage/WIP_COVERAGE.md).
 */
class SelectableChannelManagerErrorBranchTest {

    private final ServiceContext ctx = new DefaultServiceContext(ServiceUser.anonymous());

    /**
     * A connect to a port with NO listener: the async connect deterministically
     * fails, {@code finishConnect} throws, and the manager cancels the key
     * and fires DISCONNECT — the connect-failure arm.
     */
    @Test
    void connectRefusalFiresDisconnect() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var service = new DummyService("refusal-test");
        var disconnectLatch = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<String>();
        ChannelHandler handler = new NoOpHandler() {
            @Override
            public void onConnect(DataChannel channel) { events.add("CONNECT"); }
            @Override
            public void onDisconnect(DataChannel channel) { events.add("DISCONNECT"); disconnectLatch.countDown(); }
            @Override
            public void onError(DataChannel channel, Throwable cause) { events.add("ERROR"); }
        };

        // A port that was bound and is now closed: connect is refused, no timing involved.
        int deadPort;
        try (var probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }

        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        var channel = new TcpDataChannel(socketChannel);
        manager.registerChannel(service, channel, handler);
        socketChannel.connect(new InetSocketAddress("127.0.0.1", deadPort));
        manager.startEventLoop();

        assertThat(disconnectLatch.await(10, TimeUnit.SECONDS))
                .as("refused connect fires DISCONNECT")
                .isTrue();
        assertThat(events).containsExactly("DISCONNECT");
        manager.close();
    }

    /**
     * The read-error arm: a peer that closes with SO_LINGER(0) sends an
     * RST — the next {@code read()} throws an IOException regardless of
     * timing. Whether the bytes written before the RST arrive is
     * environment-dependent, so only the DISCONNECT is asserted — the arm
     * is what is under test.
     */
    @Test
    void resetAfterDataFiresDisconnect() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var service = new DummyService("rst-test");
        var disconnectLatch = new CountDownLatch(1);

        var serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        var serverThread = Thread.ofVirtual().start(() -> {
            try (var peer = serverSocket.accept()) {
                peer.setOption(StandardSocketOptions.SO_LINGER, 0); // close() sends an RST
                peer.getOutputStream().write("12345".getBytes());
                peer.getOutputStream().flush();
                Thread.sleep(200); // let the client read the data first
                peer.close(); // RST
            } catch (IOException | InterruptedException e) {
                // server-side: the RST is the point
            }
        });

        // The handler CONSUMES every delivered byte (advances the position):
        // the manager's backpressure gate only performs a new TCP read once
        // the previous flush was fully consumed — only then does the next
        // read hit the RST and throw.
        ChannelHandler handler = new NoOpHandler() {
            @Override
            public void onRead(DataChannel channel, ByteBuffer data) {
                data.position(data.limit()); // consume all
            }
            @Override
            public void onDisconnect(DataChannel channel) { disconnectLatch.countDown(); }
        };

        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        var channel = new TcpDataChannel(socketChannel);
        manager.registerChannel(service, channel, handler);
        socketChannel.connect(new InetSocketAddress("127.0.0.1", port));
        manager.startEventLoop();

        try {
            assertThat(disconnectLatch.await(10, TimeUnit.SECONDS))
                    .as("RST-driven read error fires DISCONNECT")
                    .isTrue();
            assertThat(channel.isOpen()).isFalse(); // the arm closes the channel
        } finally {
            manager.close();
            serverSocket.close();
            serverThread.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    /**
     * The writable-cycle backpressure retry: while the handler leaves a
     * remainder in the persistent TCP buffer, a writable event retries the
     * flush WITHOUT a new TCP read. A remainder that persists across many
     * select cycles (skip-every-2nd-call consumption) makes the retry arm
     * fire deterministically — in the timing-loaded E2E this arm fires only
     * if a writable event happens to land while data is still pending.
     */
    @Test
    void writableCycleRetriesPendingRemainder() throws Exception {
        var manager = new SelectableChannelManager(ctx, 64, 50);
        var service = new DummyService("writable-retry-test");
        var received = new ByteArrayOutputStream();
        var readCalls = new AtomicInteger();
        var disconnectLatch = new CountDownLatch(1);
        ChannelHandler handler = new NoOpHandler() {
            @Override
            public void onRead(DataChannel channel, ByteBuffer data) {
                int call = readCalls.incrementAndGet();
                if (call % 2 == 0) return; // protocol busy: consume 0 this cycle
                int n = Math.min(data.remaining(), 8);
                var arr = new byte[n];
                data.get(arr);
                synchronized (received) { received.write(arr, 0, n); }
            }
            @Override
            public void onWrite(DataChannel channel) {
                // keep OP_READ|OP_WRITE armed so writable events keep coming
            }
            @Override
            public void onDisconnect(DataChannel channel) { disconnectLatch.countDown(); }
        };

        var payload = new byte[256];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
        var serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        var serverThread = Thread.ofVirtual().start(() -> {
            try (var peer = serverSocket.accept()) {
                peer.getOutputStream().write(payload);
                peer.getOutputStream().flush();
                peer.shutdownOutput();
                var in = peer.getInputStream();
                while (in.read(new byte[64]) >= 0) { /* block until client closes */ }
            } catch (IOException e) {
                // client teardown
            }
        });

        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        var channel = new TcpDataChannel(socketChannel);
        manager.registerChannel(service, channel, handler);
        socketChannel.connect(new InetSocketAddress("127.0.0.1", port));
        manager.startEventLoop();

        try {
            assertThat(disconnectLatch.await(10, TimeUnit.SECONDS))
                    .as("all data delivered, then EOF")
                    .isTrue();
            // lossless + unduplicated despite the skip calls and the
            // writable-cycle retries of the pending remainder
            assertThat(received.toByteArray()).isEqualTo(payload);
        } finally {
            manager.close();
            serverSocket.close();
            serverThread.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    /**
     * The {@code ClosedSelectorException} arm of the event loop: closing the
     * selector while the loop is parked makes the loop exit at its next
     * select entry. The subsequent {@code stopEventLoop} must NOT pay its
     * 5 s join budget — the loop is already gone — which is exactly what
     * distinguishes the arm firing from the loop being parked.
     */
    @Test
    void closedSelectorExitsEventLoop() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        manager.startEventLoop();
        assertThat(manager.isEventLoopRunning()).isTrue();

        manager.getSelector().close();

        long start = System.nanoTime();
        manager.stopEventLoop();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs)
                .as("stopEventLoop returned without paying its 5 s join budget (the loop exited on the closed selector)")
                .isLessThan(4000L);
    }

    /**
     * The UDP arm of {@code unregisterChannel}: a bound datagram channel is
     * registered, then unregistered — the key is cancelled and the channel
     * closed.
     */
    @Test
    void unregisterUdpChannelCancelsKeyAndCloses() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var service = new DummyService("udp-unregister-test");

        var dc = DatagramChannel.open();
        var udpChannel = new UdpDataChannel(dc, manager.getSelector());
        udpChannel.bind(new InetSocketAddress("127.0.0.1", 0));
        manager.registerChannel(service, udpChannel);

        manager.unregisterChannel(service);
        assertThat(udpChannel.isOpen()).isFalse();
        assertThat(manager.getChannel(service)).isNull();
        manager.close();
    }

    /**
     * The same-name collision guard of {@code registerChannel}: a second
     * registration under an occupied descriptor name fails fast — and the
     * ORIGINAL holder's map entry survives (the guard is putIfAbsent-shaped:
     * a failed registration must not replace the live holder's channel with
     * a half-registered one; map lookups getChannel/getChannelPipeline/
     * updateChannelOps must keep resolving the first service). Reuse of the
     * name AFTER a clean unregister is legal — the 1:1 contract is one
     * LIVE registration per name, which is what a disconnect-then-
     * reconnect lifecycle (and the interop PER_CLASS test rigs) rely on.
     */
    @Test
    void sameNameReRegistrationFailsFastAndKeepsOriginal() throws Exception {
        var manager = new SelectableChannelManager(ctx);
        var first = new DummyService("collision-test");
        var second = new DummyService("collision-test");

        var sc1 = SocketChannel.open();
        sc1.configureBlocking(false);
        var ch1 = new TcpDataChannel(sc1);
        manager.registerChannel(first, ch1);

        var sc2 = SocketChannel.open();
        sc2.configureBlocking(false);
        var ch2 = new TcpDataChannel(sc2);
        try {
            assertThatThrownBy(() -> manager.registerChannel(second, ch2))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already has a registered primary channel");

            // The original holder's registration is untouched. (The raw
            // socket is asserted, not ch1.isOpen(): TcpDataChannel.isOpen()
            // requires CONNECTED — an unconnected channel is "not open" by
            // design, and no connect is initiated here.)
            assertThat(manager.getChannel(first)).isSameAs(ch1);
            assertThat(manager.getChannelPipeline(first)).isNotNull();
            assertThat(sc1.isOpen()).isTrue();
        } finally {
            try { sc2.close(); } catch (IOException ignored) {}
        }

        // A clean unregister frees the name: the next registration under it
        // is the legitimate reuse, not a collision. (Unconnected channels
        // read "not open" from the manager's close paths, so the test owns
        // the raw socket lifetimes.)
        manager.unregisterChannel(first);
        try { sc1.close(); } catch (IOException ignored) {}
        var sc3 = SocketChannel.open();
        sc3.configureBlocking(false);
        var ch3 = new TcpDataChannel(sc3);
        var third = new DummyService("collision-test");
        try {
            manager.registerChannel(third, ch3);
            assertThat(manager.getChannel(third)).isSameAs(ch3);
        } finally {
            manager.close();
            try { sc3.close(); } catch (IOException ignored) {}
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
            super(ByteBuffer.class, ByteBuffer.class, new ServiceDescriptor(name, "error-branch pin test"));
        }

        @Override
        protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) { return input; }

        @Override
        protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return output; }
    }
}
