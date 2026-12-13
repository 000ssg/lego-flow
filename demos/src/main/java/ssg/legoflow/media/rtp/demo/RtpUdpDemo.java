package ssg.legoflow.media.rtp.demo;

import ssg.legoflow.media.rtp.buffer.JitterBuffer;
import ssg.legoflow.media.rtp.codec.RtcpCodec;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import ssg.legoflow.media.rtp.rtcp.ReceiverReport;
import ssg.legoflow.media.rtp.rtcp.ReceptionReport;
import ssg.legoflow.media.rtp.rtcp.RtcpPacket;
import ssg.legoflow.media.rtp.rtcp.SenderReport;
import ssg.legoflow.media.rtp.session.RtpSession;
import ssg.legoflow.media.rtp.transport.RtpReceiver;
import ssg.legoflow.media.rtp.transport.RtpSender;
import ssg.legoflow.media.rtp.transport.RtpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Demonstrates RTP/RTCP (RFC 3550) over a real UDP transport: paired
 * RTP/RTCP port binding, RTP media packets through the
 * {@link RtpReceiver}'s decode → collision check → jitter-buffer path,
 * session participant registration, and the RTCP feedback loop — a
 * {@link SenderReport} from the sender and a {@link ReceiverReport} from
 * the receiver, exchanged over the RTCP channel (+1 port).
 *
 * <p>The earlier {@link DemoRtpAll} covers the codecs, jitter buffer, and
 * session state in isolation; this demo wires them through
 * {@link RtpTransport}'s real UDP channels between two loopback peers.
 *
 * <p>Flow: peer A (sender) sends 50 RTP packets to peer B; B's
 * {@link RtpReceiver} decodes them and inserts them into the jitter
 * buffer, and the session registers A as a remote participant. A then
 * sends an SR (with the true send counters); B answers with an RR whose
 * reception report is built from B's actual participant statistics.
 *
 * @since 0.2.0
 */
public final class RtpUdpDemo {

    private static final Logger LOG = LoggerFactory.getLogger(RtpUdpDemo.class);

    /** Media packets the sender transmits. */
    static final int PACKET_COUNT = 50;
    /** Demo RTP payload type (dynamic range 96-127). */
    static final int PAYLOAD_TYPE = 96;
    /** Positive-path latch budget per the D-38 30 s policy scale. */
    static final long LATCH_BUDGET_SECONDS = 30;

    /**
     * Results from running the full demo.
     *
     * @param packetsSent        RTP packets the sender transmitted
     * @param packetsReceived    RTP packets the receiver consumed (jitter-buffer ACCEPTED)
     * @param payloadMismatches  packets whose payload did not match the sent one
     * @param remoteParticipantRegistered true if B's session registered A's SSRC as a participant
     * @param senderReportReceived      true if B decoded A's SR over the RTCP channel
     * @param receiverReportReceived    true if A decoded B's RR over the RTCP channel
     * @param rrCumulativeLost          the RR reception report's cumulative loss for A's SSRC
     * @param rrHighestSequenceNumber   the RR reception report's highest sequence number for A's SSRC
     */
    public record Results(
            int packetsSent,
            int packetsReceived,
            int payloadMismatches,
            boolean remoteParticipantRegistered,
            boolean senderReportReceived,
            boolean receiverReportReceived,
            long rrCumulativeLost,
            long rrHighestSequenceNumber
    ) {}

    /**
     * Runs the demo: two loopback peers, 50 RTP packets, then the SR/RR
     * RTCP exchange.
     *
     * @return the results
     * @throws Exception if the transports cannot be bound
     */
    public static Results runAll() throws Exception {
        var transportA = bindLoopbackTransport();
        var transportB = bindLoopbackTransport();
        LOG.info("RTP UDP demo: A on {}:{}/{} B on {}:{}/{}",
                "127.0.0.1", transportA.rtpPort(), transportA.rtcpPort(),
                "127.0.0.1", transportB.rtpPort(), transportB.rtcpPort());

        var sessionA = new RtpSession("demo-sender");
        var sessionB = new RtpSession("demo-receiver");
        var destinationB = new InetSocketAddress("127.0.0.1", transportB.rtpPort());
        var destinationA = new InetSocketAddress("127.0.0.1", transportA.rtpPort());

        // B: RTP receive path — decode, collision check, jitter buffer, consumer
        var received = new AtomicInteger();
        var mismatches = new AtomicInteger();
        var rtpLatch = new CountDownLatch(PACKET_COUNT);
        var jitterBuffer = new JitterBuffer(500, 20, 200);
        var receiver = new RtpReceiver(transportB, sessionB, jitterBuffer);
        receiver.start(packet -> {
            var expected = expectedPayload(packet.header().sequenceNumber());
            if (expected != null && !expected.equals(new String(packet.payload(), StandardCharsets.UTF_8))) {
                mismatches.incrementAndGet();
            }
            received.incrementAndGet();
            rtpLatch.countDown();
        });

        // A and B: RTCP receive loops on their RTCP channels (+1 port).
        // A sends the SR (arrives at B) and B answers with the RR (arrives at A).
        var open = new AtomicBoolean(true);
        var decodedSr = new AtomicReference<RtcpPacket>();
        var srLatch = new CountDownLatch(1);
        var rtcpB = startRtcpListener(transportB, decodedSr, srLatch, open);
        var decodedRr = new AtomicReference<RtcpPacket>();
        var rrLatch = new CountDownLatch(1);
        var rtcpA = startRtcpListener(transportA, decodedRr, rrLatch, open);

        int packetsSent = 0;
        boolean senderReportReceived = false;
        boolean receiverReportReceived = false;
        long rrCumulativeLost = -1;
        long rrHighestSequence = -1;

        try {
            var senderA = new RtpSender(transportA, sessionA, destinationB);
            for (int seq = 0; seq < PACKET_COUNT; seq++) {
                senderA.send(RtpPacket.of(PAYLOAD_TYPE, seq, seq * 160L, sessionA.localSsrc(),
                        ("rtp-udp-packet-" + seq).getBytes(StandardCharsets.UTF_8)));
                packetsSent++;
            }

            boolean allReceived = rtpLatch.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);
            LOG.info("RTP: sent={} received={} mismatches={}",
                    packetsSent, received.get(), mismatches.get());
            if (!allReceived) {
                LOG.warn("RTP: only {}/{} packets received within the budget",
                        received.get(), PACKET_COUNT);
            }

            // RTCP: A sends an SR with the true counters; B answers with an RR
            // built from B's actual participant statistics
            senderA.sendRtcp(new SenderReport(
                    sessionA.localSsrc(),
                    (System.currentTimeMillis() / 1000) << 32,
                    (PACKET_COUNT - 1) * 160L,
                    packetsSent,
                    senderA.bytesSent(),
                    List.of()));
            senderReportReceived = srLatch.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

            var remoteParticipant = sessionB.getParticipant(sessionA.localSsrc());
            var rr = new ReceiverReport(sessionB.localSsrc(), remoteParticipant.isEmpty()
                    ? List.of()
                    : List.of(new ReceptionReport(
                            sessionA.localSsrc(),
                            0,
                            (int) remoteParticipant.get().packetsLost(),
                            remoteParticipant.get().highestSequenceNumber(),
                            remoteParticipant.get().jitter(),
                            0,
                            0)));
            var senderB = new RtpSender(transportB, sessionB, destinationA);
            senderB.sendRtcp(rr);
            receiverReportReceived = rrLatch.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

            if (receiverReportReceived && decodedRr.get() instanceof ReceiverReport report
                    && !report.reports().isEmpty()) {
                rrCumulativeLost = report.reports().get(0).cumulativeLost();
                rrHighestSequence = report.reports().get(0).highestSeqReceived();
            }

            return new Results(
                    packetsSent,
                    received.get(),
                    mismatches.get(),
                    remoteParticipant.isPresent(),
                    senderReportReceived,
                    receiverReportReceived,
                    rrCumulativeLost,
                    rrHighestSequence);
        } finally {
            open.set(false);
            receiver.close();
            awaitThread(rtcpA);
            awaitThread(rtcpB);
            transportA.close();
            transportB.close();
        }
    }

    /**
     * Binds a loopback {@link RtpTransport} on a free even port pair.
     * {@code RtpTransport.bind} needs an even RTP port (RTCP = +1), and a
     * single-port probe cannot guarantee the pair, so a failed bind re-rolls.
     *
     * @return a bound transport
     * @throws IOException if no free pair is found within the attempts
     */
    private static RtpTransport bindLoopbackTransport() throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 16; attempt++) {
            int candidate;
            try (var probe = DatagramChannel.open()) {
                probe.bind(new InetSocketAddress("127.0.0.1", 0));
                candidate = ((InetSocketAddress) probe.getLocalAddress()).getPort() & ~1;
            }
            try {
                return RtpTransport.bind(new InetSocketAddress("127.0.0.1", candidate), candidate);
            } catch (IOException e) {
                last = e; // port pair race — re-roll
            }
        }
        throw new IOException("No free even port pair for the RTP transport after 16 attempts", last);
    }

    /**
     * A receive vthread for one RTCP channel: decodes each datagram and
     * hands the packet to the reference + latch.
     */
    private static Thread startRtcpListener(RtpTransport transport,
                                            AtomicReference<RtcpPacket> decoded,
                                            CountDownLatch latch,
                                            AtomicBoolean open) {
        return Thread.ofVirtual().name("rtp-udp-demo-rtcp").start(() -> {
            var buffer = ByteBuffer.allocate(RtpTransport.MAX_PACKET_SIZE);
            while (open.get()) {
                try {
                    buffer.clear();
                    var from = transport.receiveRtcp(buffer);
                    if (from == null) continue;
                    buffer.flip();
                    decoded.set(RtcpCodec.decode(buffer));
                    latch.countDown();
                } catch (IOException e) {
                    break; // channel closed
                }
            }
        });
    }

    /** The payload the sender transmits at the given sequence number, or {@code null}. */
    private static String expectedPayload(int sequenceNumber) {
        return sequenceNumber < PACKET_COUNT ? "rtp-udp-packet-" + sequenceNumber : null;
    }

    private static void awaitThread(Thread thread) {
        try {
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs the demo and prints the results.
     *
     * @param args unused
     * @throws Exception if the demo fails
     */
    public static void main(String[] args) throws Exception {
        var results = runAll();
        System.out.println("RTP UDP Demo Results");
        System.out.println("  packets sent     : " + results.packetsSent());
        System.out.println("  packets received : " + results.packetsReceived());
        System.out.println("  payload mismatches: " + results.payloadMismatches());
        System.out.println("  remote participant: " + results.remoteParticipantRegistered());
        System.out.println("  SR received      : " + results.senderReportReceived());
        System.out.println("  RR received      : " + results.receiverReportReceived());
    }
}
