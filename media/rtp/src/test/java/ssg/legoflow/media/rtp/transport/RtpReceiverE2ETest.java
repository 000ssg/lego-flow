package ssg.legoflow.media.rtp.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.media.rtp.buffer.JitterBuffer;
import ssg.legoflow.media.rtp.codec.RtpCodec;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import ssg.legoflow.media.rtp.session.RtpSession;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import org.assertj.core.groups.Tuple;
import static org.assertj.core.api.Assertions.*;
/**
 * End-to-end tests for {@link RtpReceiver} over real loopback UDP
 * (self-started pair — the unit-test pattern of the root guide).
 *
 * <p>These cover the receiver data path that the codec/jitter-buffer unit
 * tests do not reach: decode on the wire, per-SSRC state isolation,
 * duplicate/late handling per source, participant statistics, and the
 * A.8 jitter publication.
 */
@Timeout(30)
class RtpReceiverE2ETest {

    /** Fixed loopback port pairs for this class (each test gets its own). */
    private static final int PORT_A = 20210;
    private static final int PORT_ISOLATION = 20212;
    private static final int PORT_DUP = 20214;
    private static final int PORT_GARBAGE = 20216;
    private static final long LOCAL_SSRC = 0xCAFEBABEL;
    private static final long SOURCE_A = 0xAAAA0001L;
    private static final long SOURCE_B = 0xBBBB0002L;

    @Test
    void testReceivesDecodedPacketsAndTracksSourceState() throws Exception {
        var transport = RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), PORT_A);
        var session = new RtpSession(LOCAL_SSRC, "local@example.com");
        var received = new ConcurrentLinkedQueue<RtpPacket>();
        var receiver = new RtpReceiver(transport, session, new JitterBuffer(100, 20, 200, 90000));
        receiver.start(received::add);
        try (var sender = DatagramChannel.open()) {
            for (int i = 0; i < 5; i++) {
                send(sender, PORT_A, RtpPacket.of(96, 100 + i, 3600L * i, SOURCE_A, new byte[]{(byte) i}));
            }
            await(() -> received.size() >= 5, 5_000);

            var source = session.getParticipant(SOURCE_A).orElseThrow();
            assertThat(source.packetsReceived()).isEqualTo(5);
            assertThat(source.bytesReceived()).isEqualTo(5); // 1-byte payloads
            assertThat(source.highestSequenceNumber()).isEqualTo(104);
            // Jitter estimate is computed (rate configured), small on clean loopback
            assertThat(source.jitter()).isBetween(0L, 3600L);

            var buffers = receiver.jitterBuffers();
            assertThat(buffers).containsOnlyKeys(SOURCE_A);
            assertThat(buffers.get(SOURCE_A).size()).isEqualTo(5);
            assertThat(buffers.get(SOURCE_A).duplicateCount()).isZero();
            assertThat(buffers.get(SOURCE_A).latePacketCount()).isZero();

            assertThat(received).hasSize(5);
            assertThat(received.peek().header().sequenceNumber()).isEqualTo(100);
            assertThat(received.peek().header().ssrc()).isEqualTo(SOURCE_A);
        } finally {
            receiver.close();
            transport.close();
        }
        assertThat(receiver.isRunning()).isFalse();
    }

    @Test
    void testForeignSourceIsIsolatedFromIntendedStream() throws Exception {
        var transport = RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), PORT_ISOLATION);
        var session = new RtpSession(LOCAL_SSRC, "local@example.com");
        var received = new ConcurrentLinkedQueue<RtpPacket>();
        var receiver = new RtpReceiver(transport, session, new JitterBuffer(100, 20, 200, 90000));
        receiver.start(received::add);
        try (var sender = DatagramChannel.open()) {
            // Source A: seq 1000, 1002; the FOREIGN source B claims seq 1001 in
            // between — the shape that corrupts a single shared sequence space
            // (B's 1001 read as A's missing packet, or A's true 1001 as B's
            // duplicate). Per RFC 3550 3.6/6.4.2 the sequence spaces are
            // per source.
            send(sender, PORT_ISOLATION, RtpPacket.of(96, 1000, 0, SOURCE_A, new byte[]{1}));
            await(() -> received.size() >= 1, 5_000);
            send(sender, PORT_ISOLATION, RtpPacket.of(96, 1001, 0, SOURCE_B, new byte[]{2}));
            send(sender, PORT_ISOLATION, RtpPacket.of(96, 1001, 3600, SOURCE_A, new byte[]{3}));
            send(sender, PORT_ISOLATION, RtpPacket.of(96, 1002, 7200, SOURCE_A, new byte[]{4}));
            await(() -> received.size() >= 4, 5_000);

            var a = session.getParticipant(SOURCE_A).orElseThrow();
            var b = session.getParticipant(SOURCE_B).orElseThrow();
            assertThat(a.packetsReceived()).isEqualTo(3);
            assertThat(b.packetsReceived()).isEqualTo(1);

            var buffers = receiver.jitterBuffers();
            assertThat(buffers).containsOnlyKeys(SOURCE_A, SOURCE_B);
            // A's own seq 1001 must NOT be misread as a duplicate of B's 1001
            assertThat(buffers.get(SOURCE_A).duplicateCount()).isZero();
            assertThat(buffers.get(SOURCE_A).latePacketCount()).isZero();
            assertThat(buffers.get(SOURCE_A).size()).isEqualTo(3);
            assertThat(buffers.get(SOURCE_B).size()).isEqualTo(1);

            assertThat(received)
                    .extracting(p -> p.header().ssrc(), p -> p.header().sequenceNumber())
                    .containsExactlyInAnyOrder(
                            Tuple.tuple(SOURCE_A, 1000),
                            Tuple.tuple(SOURCE_B, 1001),
                            Tuple.tuple(SOURCE_A, 1001),
                            Tuple.tuple(SOURCE_A, 1002));
        } finally {
            receiver.close();
            transport.close();
        }
    }

    @Test
    void testDuplicateFromSourceIsCountedNotDelivered() throws Exception {
        var transport = RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), PORT_DUP);
        var session = new RtpSession(LOCAL_SSRC, "local@example.com");
        var received = new ConcurrentLinkedQueue<RtpPacket>();
        var receiver = new RtpReceiver(transport, session, new JitterBuffer(100, 20, 200, 90000));
        receiver.start(received::add);
        try (var sender = DatagramChannel.open()) {
            send(sender, PORT_DUP, RtpPacket.of(96, 50, 0, SOURCE_A, new byte[]{1}));
            await(() -> received.size() >= 1, 5_000);
            send(sender, PORT_DUP, RtpPacket.of(96, 50, 0, SOURCE_A, new byte[]{1})); // retransmit
            // The duplicate decision and the (skipped) delivery happen in the
            // same insert call: once the count has moved, "no second delivery"
            // is already settled — no sleep needed to observe it.
            await(() -> receiver.jitterBuffers().get(SOURCE_A) != null
                    && receiver.jitterBuffers().get(SOURCE_A).duplicateCount() >= 1, 5_000);

            var buffers = receiver.jitterBuffers();
            assertThat(buffers.get(SOURCE_A).duplicateCount()).isEqualTo(1);
            assertThat(received).hasSize(1);
        } finally {
            receiver.close();
            transport.close();
        }
    }

    @Test
    void testUndecodableDatagramIsSkippedNotFatal() throws Exception {
        var transport = RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), PORT_GARBAGE);
        var session = new RtpSession(LOCAL_SSRC, "local@example.com");
        var received = new ConcurrentLinkedQueue<RtpPacket>();
        var receiver = new RtpReceiver(transport, session, new JitterBuffer(100, 20, 200, 90000));
        receiver.start(received::add);
        try (var sender = DatagramChannel.open()) {
            // 5 bytes: shorter than the 12-byte fixed header — must be dropped,
            // not crash the loop
            var garbage = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5});
            sender.send(garbage, new InetSocketAddress("127.0.0.1", PORT_GARBAGE));
            send(sender, PORT_GARBAGE, RtpPacket.of(96, 70, 0, SOURCE_A, new byte[]{9}));
            await(() -> received.size() >= 1, 5_000);

            assertThat(received).hasSize(1);
            assertThat(received.peek().header().sequenceNumber()).isEqualTo(70);
            assertThat(receiver.isRunning()).isTrue();
        } finally {
            receiver.close();
            transport.close();
        }
    }

    // ---- helpers ----

    private static void send(DatagramChannel sender, int port, RtpPacket packet) throws Exception {
        sender.send(RtpCodec.encode(packet), new InetSocketAddress("127.0.0.1", port));
    }

    private static void await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        var deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("Condition not met within " + timeoutMs + " ms");
            }
            Thread.sleep(10);
        }
    }
}
