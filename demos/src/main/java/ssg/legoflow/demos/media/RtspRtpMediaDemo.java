package ssg.legoflow.demos.media;

import ssg.legoflow.media.common.builder.MediaBuilder;
import ssg.legoflow.media.common.builder.SessionBuilder;
import ssg.legoflow.media.common.sdp.ConnectionInfo;
import ssg.legoflow.media.common.sdp.Direction;
import ssg.legoflow.media.common.sdp.MediaType;
import ssg.legoflow.media.common.sdp.RtpMap;
import ssg.legoflow.media.common.sdp.SessionDescription;
import ssg.legoflow.media.common.sdp.TransportProtocol;
import ssg.legoflow.media.rtp.buffer.JitterBuffer;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import ssg.legoflow.media.rtp.session.RtpSession;
import ssg.legoflow.media.rtp.transport.RtpReceiver;
import ssg.legoflow.media.rtp.transport.RtpSender;
import ssg.legoflow.media.rtp.transport.RtpTransport;
import ssg.legoflow.media.rtsp.client.RtspClient;
import ssg.legoflow.media.rtsp.server.MediaSource;
import ssg.legoflow.media.rtsp.server.RtspServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Demonstrates a multi-protocol composition: an RTSP control session
 * (RFC 2326) driving a real RTP media flow (RFC 3550) between two
 * loopback peers.
 *
 * <p>The RTSP modules do the protocol work — a real {@link RtspServer}
 * (SDP over DESCRIBE, session setup over SETUP with the negotiated
 * transport, the PLAY/PAUSE/TEARDOWN state machine) and a real
 * {@link RtspClient} — while the RTP module carries the media: the
 * "server" side sends RTP packets on a real UDP port pair for the
 * duration of each PLAY, and the client's {@link RtpReceiver} decodes
 * them through the jitter buffer.
 *
 * <p>Benefits/drawbacks (see the README): the split keeps the control
 * channel (TCP, session state, profiles) separate from the media
 * channel (UDP, low latency, no head-of-line blocking) and each module
 * stays reusable alone; the price is two transports, two port pairs to
 * negotiate, and the demo-side media pump that stands in for a real
 * encoder.
 *
 * @since 0.2.0
 */
public final class RtspRtpMediaDemo {

    private static final Logger LOG = LoggerFactory.getLogger(RtspRtpMediaDemo.class);

    /** RTP packets sent during each PLAY phase. */
    static final int PACKETS_PER_PHASE = 25;
    /** Demo RTP payload type. */
    static final int PAYLOAD_TYPE = 96;
    /** Positive-path latch budget per the D-38 30 s policy scale. */
    static final long LATCH_BUDGET_SECONDS = 30;

    /**
     * Results from running the full demo.
     *
     * @param describeOk        true if DESCRIBE returned the SDP with the RTP/AVP media line
     * @param setupOk           true if SETUP negotiated the transport for the bound client port pair
     * @param playOk            true if PLAY succeeded
     * @param phase1Packets     RTP packets received during the first PLAY
     * @param pauseOk           true if PAUSE succeeded
     * @param resumeOk          true if the resumed PLAY succeeded
     * @param phase2Packets     RTP packets received during the resumed PLAY
     * @param teardownOk        true if TEARDOWN succeeded
     */
    public record Results(
            boolean describeOk,
            boolean setupOk,
            boolean playOk,
            int phase1Packets,
            boolean pauseOk,
            boolean resumeOk,
            int phase2Packets,
            boolean teardownOk
    ) {}

    /**
     * Runs the RTSP control session with a real RTP media flow on each
     * PLAY phase.
     *
     * @return the results
     * @throws Exception if the transports cannot be bound or the server fails
     */
    public static Results runAll() throws Exception {
        // Client RTP: a bound UDP port pair the client advertises in SETUP
        var clientTransport = bindLoopbackTransport();
        int clientRtpPort = clientTransport.rtpPort();

        // Client RTP receive path: decode + jitter buffer + consumer
        var clientSession = new RtpSession("rtsp-rtp-client");
        var received = new AtomicInteger();
        var phaseLatch = new AtomicReference<CountDownLatch>();
        var receiver = new RtpReceiver(clientTransport, clientSession, new JitterBuffer(500, 20, 200));
        receiver.start(packet -> {
            received.incrementAndGet();
            var latch = phaseLatch.get();
            if (latch != null) {
                latch.countDown();
            }
        });

        // Server: real RTSP control endpoint + a bound RTP port pair for media
        var server = new RtspServer(0);
        server.registerMedia(new DemoMediaSource());
        server.start();
        var serverTransport = bindLoopbackTransport();
        var serverSession = new RtpSession("rtsp-rtp-server");

        int phase1Packets = 0;
        int phase2Packets = 0;
        boolean describeOk = false;
        boolean setupOk = false;
        boolean playOk = false;
        boolean pauseOk = false;
        boolean resumeOk = false;
        boolean teardownOk = false;

        try {
            var client = new RtspClient("rtsp://127.0.0.1:" + server.port() + "/demo/stream", server);

            // DESCRIBE: the SDP must carry the RTP/AVP media
            var describe = client.describe();
            describeOk = describe.isSuccess()
                    && describe.bodyAsString().contains("RTP/AVP")
                    && describe.bodyAsString().contains("a=rtpmap:" + PAYLOAD_TYPE);

            // SETUP: advertise the bound client UDP port pair
            var setup = client.setup("RTP/AVP;unicast;client_port=" + clientRtpPort + "-" + (clientRtpPort + 1));
            setupOk = setup.transport() != null;

            // PLAY phase 1: the media flow runs while the session is PLAYING.
            // The RTP sequence counter is continuous across the paused
            // interval (a resumed stream continues its counter, and the
            // jitter buffer would otherwise flag the restarted sequence as
            // duplicates of the buffered phase-1 packets).
            var nextSeq = 0;
            var playResponse = client.play();
            playOk = playResponse.isSuccess();
            if (playOk) {
                var phase1 = runMediaPhase(serverTransport, serverSession, clientRtpPort,
                        received, phaseLatch, 0, nextSeq);
                phase1Packets = phase1.packets();
                nextSeq = phase1.nextSeq();
            }

            // PAUSE stops the flow
            var pauseResponse = client.pause();
            pauseOk = pauseResponse.isSuccess();

            // PLAY (resume): a second media phase
            var resumeResponse = client.play("npt=5-");
            resumeOk = resumeResponse.isSuccess();
            if (resumeOk) {
                var phase2 = runMediaPhase(serverTransport, serverSession, clientRtpPort,
                        received, phaseLatch, phase1Packets, nextSeq);
                phase2Packets = phase2.packets();
            }

            // TEARDOWN closes the session
            var teardown = client.teardown();
            teardownOk = teardown.isSuccess();
            client.close();

            LOG.info("RTSP+RTP demo: describe={} setup={} play={} phase1={} pause={} "
                            + "resume={} phase2={} teardown={}",
                    describeOk, setupOk, playOk, phase1Packets, pauseOk,
                    resumeOk, phase2Packets, teardownOk);

            return new Results(describeOk, setupOk, playOk, phase1Packets,
                    pauseOk, resumeOk, phase2Packets, teardownOk);
        } finally {
            receiver.close();
            server.close();
            clientTransport.close();
            serverTransport.close();
        }
    }

    /** One media phase's outcome. */
    private record PhaseOutcome(int packets, int nextSeq) {}

    /**
     * Sends one phase of RTP packets to the client's RTP port and returns
     * the number of packets that arrived (the consumer counts the phase's
     * latch; the total counter's snapshot gives the phase boundary).
     *
     * @param previousPhaseTotal the total counter before this phase
     * @param startSeq           the phase's first RTP sequence number
     * @return the packets arrived in this phase and the next phase's start
     */
    private static PhaseOutcome runMediaPhase(RtpTransport serverTransport, RtpSession serverSession,
                                              int clientRtpPort, AtomicInteger received,
                                              AtomicReference<CountDownLatch> phaseLatch,
                                              int previousPhaseTotal, int startSeq) throws Exception {
        var latch = new CountDownLatch(PACKETS_PER_PHASE);
        phaseLatch.set(latch);
        var sender = new RtpSender(serverTransport, serverSession,
                new InetSocketAddress("127.0.0.1", clientRtpPort));
        for (int offset = 0; offset < PACKETS_PER_PHASE; offset++) {
            int seq = (startSeq + offset) & 0xFFFF;
            sender.send(RtpPacket.of(PAYLOAD_TYPE, seq, (startSeq + offset) * 160L,
                    serverSession.localSsrc(),
                    ("rtsp-media-" + seq).getBytes(StandardCharsets.UTF_8)));
        }
        latch.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);
        phaseLatch.set(null);
        return new PhaseOutcome(received.get() - previousPhaseTotal,
                (startSeq + PACKETS_PER_PHASE) & 0xFFFF);
    }

    /**
     * Binds a loopback {@link RtpTransport} on a free even port pair (the
     * RTCP channel is +1, so port 0 cannot be used — probe + re-roll on a
     * failed bind).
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

    /** The SDP served by the demo media source (RTP/AVP, PT 96). */
    public static final class DemoMediaSource implements MediaSource {

        @Override
        public String path() {
            return "/demo/stream";
        }

        @Override
        public SessionDescription describe() {
            // The builders are the documented SDP construction path:
            // MediaBuilder.rtpMap() emits the a=rtpmap attribute alongside
            // the typed entry (the raw constructor does not, and the writer
            // serializes media attributes from the attribute list).
            var media = new MediaBuilder(MediaType.VIDEO, 0, TransportProtocol.RTP_AVP)
                    .format(PAYLOAD_TYPE)
                    .connectionInfo(ConnectionInfo.unicast("IN", "IP4", "0.0.0.0"))
                    .direction(Direction.SENDONLY)
                    .rtpMap(RtpMap.of(PAYLOAD_TYPE, "DEMO", 90000))
                    .attribute("control", "trackID=0")
                    .build();
            return new SessionBuilder()
                    .origin("-", 12345L, 1L, "IN", "IP4", "127.0.0.1")
                    .sessionName("RTSP+RTP Demo Stream")
                    .sessionInfo("A demo RTSP stream carrying real RTP media")
                    .connectionInfo(ConnectionInfo.unicast("IN", "IP4", "0.0.0.0"))
                    .attribute("tool", "LegoFlow RTSP+RTP demo")
                    .media(media)
                    .build();
        }

        @Override
        public Optional<Double> duration() {
            return Optional.empty(); // live stream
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
        System.out.println("RTSP+RTP Media Demo Results");
        System.out.println("  DESCRIBE ok   : " + results.describeOk());
        System.out.println("  SETUP ok      : " + results.setupOk());
        System.out.println("  PLAY ok       : " + results.playOk());
        System.out.println("  phase 1 pkts  : " + results.phase1Packets());
        System.out.println("  PAUSE ok      : " + results.pauseOk());
        System.out.println("  resume ok     : " + results.resumeOk());
        System.out.println("  phase 2 pkts  : " + results.phase2Packets());
        System.out.println("  TEARDOWN ok   : " + results.teardownOk());
    }
}
