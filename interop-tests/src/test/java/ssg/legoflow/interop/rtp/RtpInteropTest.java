package ssg.legoflow.interop.rtp;

import org.junit.jupiter.api.*;
import ssg.legoflow.media.rtp.buffer.JitterBuffer;
import ssg.legoflow.media.rtp.codec.RtpCodec;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import ssg.legoflow.media.rtp.session.RtpSession;
import ssg.legoflow.media.rtp.transport.RtpReceiver;
import ssg.legoflow.media.rtp.transport.RtpTransport;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import static org.assertj.core.api.Assertions.*;

/**
 * Interoperability test: Lego Flow RTP stack ↔ ffmpeg raw RTP/UDP publisher
 * (the `ffmpeg-rtp` service in `docker-compose.infra.yml` — a production-
 * style media source streaming an endless lavfi test pattern as H.264).
 *
 * <p>The direction is the REVERSE of the other interops: the container is
 * the SENDER (bridge traffic to {@code host.docker.internal:51060}); this
 * test binds 0.0.0.0:51060 on the test host. No published port, hence no
 * dependence on the host's published-UDP forwarding.
 *
 * <p>What this verifies live: wire-format decoding of a third-party encoder
 * (RTPv2, the constant payload type from the reference's rtpmap, the
 * 90 kHz media clock stepping 3600 ticks/frame at 25 fps, frame-boundary
 * markers, RFC 6184 NAL/STAP/FU payloads), per-SSRC session and jitter-
 * buffer bookkeeping (a foreign-SSRC datagram on the same port gets its
 * own isolated buffer and cannot enter the stream's sequence space —
 * RFC 3550 3.6/6.4.2, the stray-dagram regression), and the RFC 3550 A.8
 * interarrival jitter estimate driven by REAL arrivals (the algorithm
 * itself is pinned exactly by the module unit tests with a clock seam;
 * here the wiring is what is under test).
 *
 * <p>What it does NOT assert: RTCP. The reference's unicast rtp muxer was
 * verified live to send RTP ONLY (no RTCP, not even a BYE with
 * {@code send_bye}), so the RTCP codec is pinned to the RFC 3550 §6
 * layout by the module's golden vectors instead of a live exchange.
 *
 * <p>Sequence-continuity tolerance: 1% of transitions. A dropped datagram
 * in the container→host vnet under a whole-JVM stall (the documented
 * 5–15 s dispatch regime) is environmental, not a codec defect — a lego
 * defect would corrupt a packet's FIELDS, and those are asserted at 100%.
 *
 * <p>Configuration via system properties:
 *   interop.rtp.port (default: 51060 — must match the compose service)
 */
@Tag("interop-infra")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RtpInteropTest {

    private static final int DEFAULT_PORT = 51060;
    /** ffmpeg's unicast rtp muxer announces {@code a=rtpmap:96 H264/90000}. */
    private static final int PAYLOAD_TYPE = 96;
    /** H.264 media clock; 25 fps => 3600 ticks per frame. */
    private static final long TICKS_PER_FRAME = 3600L;
    /** RFC 6184: NAL types a frame START may carry — slice(1)/IDR(5)/
     *  SPS(7)/PPS(8)/STAP-A(24)/STAP-B(25), or a FU-A(28) continuation when
     *  the frame's first packet was lost in transit. */
    private static final Set<Integer> FRAME_START_NAL_TYPES = Set.of(1, 5, 7, 8, 24, 25, 28);
    private static final int SAMPLE_SIZE = 100;

    private final int port =
            Integer.parseInt(System.getProperty("interop.rtp.port", String.valueOf(DEFAULT_PORT)));

    private RtpTransport transport;
    private RtpSession session;
    private RtpReceiver receiver;
    private final Queue<RtpPacket> delivered = new ConcurrentLinkedQueue<>();
    private long streamSsrc;

    @BeforeAll
    void startReceiver() throws Exception {
        // Wildcard bind: the publisher's datagrams arrive via the docker
        // bridge (the VM's IP), not loopback.
        transport = RtpTransport.bind(InetSocketAddress.createUnresolved("0.0.0.0", 0), port);
        session = new RtpSession("lego-interop");
        // The template carries the H.264 media clock so every arriving
        // source gets an A.8-capable buffer.
        var bufferTemplate = new JitterBuffer(500, 20, 200, 90_000);
        receiver = new RtpReceiver(transport, session, bufferTemplate);
        receiver.start(delivered::add);

        // Readiness: a stream is "present" when ONE SSRC has produced 10
        // packets (a stray 1–2 datagram from another process does not
        // qualify). Bounded — the compose healthcheck covers the container,
        // this re-verifies the stream on ITS OWN endpoint.
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        Map<Long, Integer> counts = new HashMap<>();
        while (System.nanoTime() < deadline) {
            RtpPacket p;
            while ((p = delivered.poll()) != null) {
                counts.merge(p.header().ssrc(), 1, Integer::sum);
            }
            long best = counts.values().stream().mapToInt(Integer::intValue).max().orElse(0);
            if (best >= 10) {
                streamSsrc = counts.entrySet().stream()
                        .max(Map.Entry.comparingByValue())
                        .orElseThrow()
                        .getKey();
                return;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException(
                "No RTP stream on 0.0.0.0:" + port + " within 30 s. Start the publisher: "
                        + "docker compose -f interop-tests/docker-compose.infra.yml up -d --build ffmpeg-rtp "
                        + "(check state with: docker compose -f interop-tests/docker-compose.infra.yml ps ffmpeg-rtp)");
    }

    @AfterAll
    void stopReceiver() throws Exception {
        if (receiver != null) {
            receiver.close();
        }
        if (transport != null) {
            transport.close();
        }
    }

    /**
     * The stream as a whole: every field a codec defect could corrupt is
     * asserted at 100%; in-transit loss (environmental) is bounded at 1%.
     */
    @Test
    void testReceivesFfmpegH264RtpStream() throws Exception {
        List<RtpPacket> sample = collectStream(SAMPLE_SIZE, Duration.ofSeconds(60));
        assertThat(sample)
                .as("100 stream packets within 60 s (a stalled or missing publisher yields few)")
                .hasSize(SAMPLE_SIZE);
        assertStreamIntegrity(sample, "stream sample");

        var participant = session.getParticipant(streamSsrc)
                .orElseThrow(() -> new AssertionError("stream participant missing"));
        assertThat(participant.packetsReceived())
                .as("session bookkeeping counts every decoded stream packet")
                .isGreaterThanOrEqualTo(SAMPLE_SIZE);
        assertThat(participant.bytesReceived()).isGreaterThan(0);
        // A.8 wiring: a finite, non-negative estimate driven by real
        // arrivals (the exact algorithm is pinned by the module unit tests).
        assertThat(participant.jitter())
                .as("jitter estimate bounded by the worst-case stall x clock rate")
                .isBetween(0L, 1_620_000L);

        var buffer = receiver.jitterBuffers().get(streamSsrc);
        assertThat(buffer).as("the stream got its own per-SSRC jitter buffer").isNotNull();
        assertThat(buffer.duplicateCount()).isZero();
        assertThat(buffer.latePacketCount()).isZero();
        // totalReceived, not totalPlayed: the interop consumer is a sink
        // (it receives at insert and never polls), so the buffer still
        // HOLDS the packets for playout
        assertThat(buffer.totalReceived()).isGreaterThanOrEqualTo(SAMPLE_SIZE);
        assertThat(buffer.size()).isBetween(1, buffer.capacity());
    }

    /**
     * Stray-foreign-SSRC isolation — the live regression net for the
     * per-source buffer design (RFC 3550 3.6/6.4.2). A foreign source
     * occupies the stream's NEXT sequence numbers (the shape that a shared
     * sequence space would corrupt: the real packets at those numbers
     * classify as duplicates and are dropped). With per-SSRC buffers the
     * burst lands in its own buffer, and the stream's buffer shows zero
     * duplicate/late either way.
     */
    @Test
    void testForeignSsrcIsIsolatedFromTheStream() throws Exception {
        List<RtpPacket> before = collectStream(10, Duration.ofSeconds(30));
        assertThat(before).hasSize(10);
        int lastSeq = before.getLast().header().sequenceNumber();
        long lastTs = before.getLast().header().timestamp();
        long foreignSsrc = streamSsrc == 0xDEADBEEFL ? 0x12345678L : 0xDEADBEEFL;

        // 200 foreign datagrams covering the stream's next 200 sequence
        // numbers, sent in one tight burst from a second host socket.
        try (DatagramChannel injector = DatagramChannel.open()) {
            for (int i = 1; i <= 200; i++) {
                var foreign = RtpPacket.of(PAYLOAD_TYPE, (lastSeq + i) & 0xFFFF, lastTs,
                        foreignSsrc, new byte[20]);
                ByteBuffer encoded = RtpCodec.encode(foreign);
                injector.send(encoded, new InetSocketAddress("127.0.0.1", port));
            }
        }

        List<RtpPacket> after = collectStream(30, Duration.ofSeconds(30));
        assertThat(after)
                .as("the stream keeps flowing across the injected sequence window")
                .hasSize(30);
        assertStreamIntegrity(after, "post-injection stream");

        var buffers = receiver.jitterBuffers();
        var foreignBuffer = buffers.get(foreignSsrc);
        assertThat(foreignBuffer)
                .as("the foreign source got its own isolated buffer")
                .isNotNull();
        assertThat(foreignBuffer.totalReceived())
                .as("all burst datagrams were accounted in the foreign buffer (loopback drops nothing)")
                .isGreaterThanOrEqualTo(198);

        var streamBuffer = buffers.get(streamSsrc);
        assertThat(streamBuffer).isNotNull();
        assertThat(streamBuffer.duplicateCount())
                .as("no foreign sequence number entered the stream's sequence space")
                .isZero();
        assertThat(streamBuffer.latePacketCount()).isZero();
    }

    // ---- helpers ----

    /** Drains the consumer queue, keeping only the stream's packets. */
    private List<RtpPacket> collectStream(int count, Duration budget) throws InterruptedException {
        var out = new ArrayList<RtpPacket>();
        long deadline = System.nanoTime() + budget.toNanos();
        while (out.size() < count && System.nanoTime() < deadline) {
            RtpPacket p;
            while ((p = delivered.poll()) != null) {
                // stop collecting at the budget (a full drain would overshoot);
                // the surplus stays counted in the session/buffer stats
                if (out.size() < count && p.header().ssrc() == streamSsrc) {
                    out.add(p);
                }
            }
            if (out.size() < count) {
                Thread.sleep(50);
            }
        }
        return out;
    }

    private record Run(int from, int to) {}

    /**
     * Asserts the integrity of a sample of the stream.
     *
     * <p>The consumer sees ARRIVAL order; the sample is re-ordered into
     * LOGICAL stream order before asserting — the module's jitter buffer
     * exists to re-establish exactly this order. Sequence is 16-bit
     * circular, so the sort key is the SIGNED circular delta from the
     * sample's median sequence: the median is inside the sample's arc,
     * every other packet is within the forward half-circle of it (a 65535
     * -> 0 wrap inside the sample cannot split the window), and signed
     * deltas order the arc as a plain linear range.
     */
    private void assertStreamIntegrity(List<RtpPacket> sample, String context) {
        int[] sortedSeqs = sample.stream()
                .mapToInt(p -> p.header().sequenceNumber())
                .sorted()
                .toArray();
        int anchor = sortedSeqs[sortedSeqs.length / 2];
        Integer[] order = new Integer[sample.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(
                delta(sample.get(a).header().sequenceNumber(), anchor),
                delta(sample.get(b).header().sequenceNumber(), anchor)));
        List<RtpPacket> ordered = new ArrayList<>(sample.size());
        for (int idx : order) {
            ordered.add(sample.get(idx));
        }
        int span = delta(ordered.getLast().header().sequenceNumber(), anchor)
                - delta(ordered.getFirst().header().sequenceNumber(), anchor);
        assertThat(span)
                .as("%s: the sample is one contiguous arc of the sequence space (a span this wide means a restart, not a stream)",
                        context)
                .isBetween(0, 0x8000 - 1);

        int badVersion = 0, badPayloadType = 0, emptyPayload = 0;
        int badTimestampStep = 0, badNalStart = 0, markerMidRun = 0, duplicateDelivery = 0;
        long lost = 0;
        int maxGap = 0, transitions = 0, frameCompleteRuns = 0, runsMissingFinalMarker = 0;

        for (int i = 0; i < ordered.size(); i++) {
            RtpPacket p = ordered.get(i);
            if (p.header().version() != 2) {
                badVersion++;
            }
            if (p.header().payloadType() != PAYLOAD_TYPE) {
                badPayloadType++;
            }
            if (p.payload().length == 0) {
                emptyPayload++;
            }
            if (i > 0) {
                long tsStep = (p.header().timestamp()
                        - ordered.get(i - 1).header().timestamp()) & 0xFFFFFFFFL;
                if (tsStep % TICKS_PER_FRAME != 0) {
                    badTimestampStep++;
                }
                int gap = delta(p.header().sequenceNumber(), anchor)
                        - delta(ordered.get(i - 1).header().sequenceNumber(), anchor);
                transitions++;
                if (gap < 1) {
                    duplicateDelivery++;
                } else if (gap > 1) {
                    lost += gap - 1;
                    maxGap = Math.max(maxGap, gap);
                }
            }
        }

        // Runs of equal timestamp (= fragments of one media frame).
        var runs = new ArrayList<Run>();
        int runStart = 0;
        for (int i = 1; i <= ordered.size(); i++) {
            boolean end = i == ordered.size()
                    || ordered.get(i).header().timestamp()
                    != ordered.get(i - 1).header().timestamp();
            if (end) {
                runs.add(new Run(runStart, i - 1));
                runStart = i;
            }
        }
        for (int r = 0; r < runs.size(); r++) {
            Run run = runs.get(r);
            int nalType = ordered.get(run.from()).payload()[0] & 0x1F;
            if (!FRAME_START_NAL_TYPES.contains(nalType)) {
                badNalStart++;
            }
            for (int i = run.from(); i < run.to(); i++) {
                if (ordered.get(i).header().marker()) {
                    markerMidRun++;
                }
            }
            if (r + 1 < runs.size()) {
                Run next = runs.get(r + 1);
                int boundaryGap = delta(ordered.get(next.from()).header().sequenceNumber(), anchor)
                        - delta(ordered.get(run.to()).header().sequenceNumber(), anchor);
                // A frame-complete boundary (no loss across it) MUST end
                // with the marker on the frame's last packet.
                if (boundaryGap == 1) {
                    frameCompleteRuns++;
                    if (!ordered.get(run.to()).header().marker()) {
                        runsMissingFinalMarker++;
                    }
                }
            }
        }

        assertThat(badVersion).as("%s: every packet is RTPv2", context).isZero();
        assertThat(badPayloadType)
                .as("%s: constant payload type %d (the reference's rtpmap)", context, PAYLOAD_TYPE)
                .isZero();
        assertThat(emptyPayload).as("%s: every packet carries media", context).isZero();
        assertThat(badTimestampStep)
                .as("%s: the 90 kHz media clock steps by exact multiples of %d ticks (25 fps)",
                        context, TICKS_PER_FRAME)
                .isZero();
        assertThat(badNalStart)
                .as("%s: every frame starts with a valid RFC 6184 NAL/STAP/FU type", context)
                .isZero();
        assertThat(markerMidRun)
                .as("%s: the marker marks the LAST packet of a frame only", context)
                .isZero();
        assertThat(runsMissingFinalMarker)
                .as("%s: frame-complete runs end with the marker", context)
                .isZero();
        assertThat(duplicateDelivery)
                .as("%s: no sequence number is delivered twice (the buffer deduplicates)", context)
                .isZero();
        assertThat(frameCompleteRuns)
                .as("%s: at least one complete frame boundary in the sample", context)
                .isGreaterThanOrEqualTo(1);
        double lossFraction = transitions == 0 ? 0 : (double) lost / transitions;
        assertThat(lossFraction)
                .as("%s: <=1%% in-transit loss (environmental, not a codec defect) — lost=%d over %d transitions, maxGap=%d",
                        context, lost, transitions, maxGap)
                .isLessThanOrEqualTo(0.01);
        assertThat(maxGap)
                .as("%s: loss is bounded (the stream never breaks)", context)
                .isLessThanOrEqualTo(9000);
    }

    /** Signed 16-bit circular delta from the sample's median anchor. */
    private static int delta(int seq, int anchor) {
        int d = (seq - anchor) & 0xFFFF;
        return d > 0x7FFF ? d - 0x10000 : d;
    }
}
