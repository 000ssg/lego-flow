package ssg.legoflow.service.manager;

import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramHandler;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.UdpDataChannel;
import ssg.legoflow.service.demo.udp.UdpEchoService;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Event-loop-level regression tests for datagram dispatch (WIP.md D-9).
 *
 * <p>Before the D-9 fix, the inherited {@code dispatchKey} read a datagram
 * via a stream {@code read()} (discarding the sender) and fired
 * {@code fireRead}; the {@code DatagramHandler.onRead} default then called
 * {@code receiveDatagram()} a second time — with two queued datagrams it
 * delivered the second and lost the first, with one queued it lost it
 * entirely. The pre-existing {@code UdpChannelManagerTest} never caught this
 * because it drives dispatch manually instead of through the event loop.
 *
 * <p>These tests send real loopback datagrams to a channel registered with a
 * RUNNING event loop and assert delivery through the loop: a single datagram
 * (the previously-lost case) and a two-datagram burst (both, in order, with
 * the sender address preserved). Both managers are covered: the plain
 * {@link SelectableChannelManager} (the path the protocol service branches
 * use via the context) and {@link UdpChannelManager} (its own dispatch pool).
 */
@Timeout(30)
class UdpEventLoopDispatchTest {

    record Received(SocketAddress sender, String payload) {}

    /** A registered, event-loop-driven UDP channel plus delivery capture. */
    static class Rig implements AutoCloseable {
        final SelectableChannelManager manager;
        final UdpDataChannel udp;
        final CountDownLatch latch;
        final List<Received> received = new CopyOnWriteArrayList<>();

        Rig(SelectableChannelManager manager, CountDownLatch latch) throws Exception {
            this.manager = manager;
            this.latch = latch;
            var service = new UdpEchoService();
            manager.register(service);
            var raw = DatagramChannel.open();
            udp = new UdpDataChannel(raw, manager.getSelector());
            udp.bind(new InetSocketAddress("127.0.0.1", 0));
            manager.registerChannel(service, udp, new DatagramHandler() {
                @Override
                public void onDatagram(DataChannel channel, DatagramPacketInfo packet) {
                    received.add(new Received(packet.sender(), new String(packet.toByteArray())));
                    latch.countDown();
                }

                @Override
                public void onSendComplete(DataChannel channel, SocketAddress target) {}
            });
            manager.startEventLoop();
        }

        @Override
        public void close() {
            manager.close();
        }
    }

    /**
     * The sender's effective address is its local PORT on the route to the
     * receiver — the address family follows the route (a wildcard IPv6
     * socket sending to 127.0.0.1 reports the source as the IPv4 loopback),
     * so only the port is asserted.
     */
    private static void assertSender(Received received, DatagramChannel sender) throws Exception {
        assertThat(received.sender()).isInstanceOf(InetSocketAddress.class);
        assertThat(((InetSocketAddress) received.sender()).getPort())
                .isEqualTo(((InetSocketAddress) sender.getLocalAddress()).getPort());
    }

    @Test
    void parentManagerDeliversSingleDatagram() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        try (var rig = new Rig(new SelectableChannelManager(ctx, 8192, 20), new CountDownLatch(1))) {
            var sender = DatagramChannel.open();
            try {
                sender.send(ByteBuffer.wrap("one".getBytes()), rig.udp.getLocalAddress());

                assertThat(rig.latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(rig.received).hasSize(1);
                assertThat(rig.received.getFirst().payload()).isEqualTo("one");
                assertSender(rig.received.getFirst(), sender);
            } finally {
                sender.close();
            }
        }
    }

    @Test
    void parentManagerDeliversBurstInOrderWithSenders() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        try (var rig = new Rig(new SelectableChannelManager(ctx, 8192, 20), new CountDownLatch(2))) {
            var sender = DatagramChannel.open();
            try {
                sender.send(ByteBuffer.wrap("a".getBytes()), rig.udp.getLocalAddress());
                sender.send(ByteBuffer.wrap("b".getBytes()), rig.udp.getLocalAddress());

                assertThat(rig.latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(rig.received).hasSize(2);
                assertThat(rig.received.getFirst().payload()).isEqualTo("a");
                assertThat(rig.received.get(1).payload()).isEqualTo("b");
                assertSender(rig.received.getFirst(), sender);
                assertSender(rig.received.get(1), sender);
            } finally {
                sender.close();
            }
        }
    }

    @Test
    void udpChannelManagerDeliversSingleDatagram() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        try (var rig = new Rig(new UdpChannelManager(ctx, 8192, 20), new CountDownLatch(1))) {
            var sender = DatagramChannel.open();
            try {
                sender.send(ByteBuffer.wrap("one".getBytes()), rig.udp.getLocalAddress());

                assertThat(rig.latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(rig.received).hasSize(1);
                assertThat(rig.received.getFirst().payload()).isEqualTo("one");
                assertSender(rig.received.getFirst(), sender);
            } finally {
                sender.close();
            }
        }
    }

    @Test
    void udpChannelManagerDeliversBurstInOrderWithSenders() throws Exception {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        try (var rig = new Rig(new UdpChannelManager(ctx, 8192, 20), new CountDownLatch(2))) {
            var sender = DatagramChannel.open();
            try {
                sender.send(ByteBuffer.wrap("a".getBytes()), rig.udp.getLocalAddress());
                sender.send(ByteBuffer.wrap("b".getBytes()), rig.udp.getLocalAddress());

                assertThat(rig.latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(rig.received).hasSize(2);
                assertThat(rig.received.getFirst().payload()).isEqualTo("a");
                assertThat(rig.received.get(1).payload()).isEqualTo("b");
                assertSender(rig.received.getFirst(), sender);
                assertSender(rig.received.get(1), sender);
            } finally {
                sender.close();
            }
        }
    }
}
