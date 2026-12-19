package ssg.legoflow.http3.quic;

import ssg.legoflow.http3.quic.QuicLossDetection.PacketNumberSpace;
import org.junit.jupiter.api.Test;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

/**
 * RTT samples and detection arms are driven by an EXPLICIT monotonic
 * clock (the package-private {@code QuicLossDetection(LongSupplier)}
 * seam), not by Thread.sleep: a sleep is only a LOWER bound on elapsed
 * time — under CI load (macOS/Windows overshoot 50 ms+) the RTT sample
 * it produces inflates, and the 9/8*max(smoothed, latest) threshold
 * can grow past a fixed aging budget, flipping the loss decision
 * (CI 136301938294: testTimeThresholdLossDetection starved on macOS
 * while passing locally). Explicit timestamps pin the branches
 * deterministically on every platform (D-55).
 */
class QuicLossDetectionTest {

    @Test
    void testInitialRttValues() {
        var ld = new QuicLossDetection();
        assertThat(ld.smoothedRtt()).isEqualTo(QuicLossDetection.INITIAL_RTT_MS);
        assertThat(ld.rttVariance()).isEqualTo(QuicLossDetection.INITIAL_RTT_MS / 2);
        assertThat(ld.minRtt()).isEqualTo(Long.MAX_VALUE);
        assertThat(ld.latestRtt()).isEqualTo(0);
        assertThat(ld.ptoCount()).isEqualTo(0);
    }

    @Test
    void testOnPacketSentTracksPackets() {
        var ld = new QuicLossDetection();
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 0, true, 1200);
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 1, true, 1200);
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 2, false, 100);

        assertThat(ld.trackedPacketCount(PacketNumberSpace.APPLICATION_DATA)).isEqualTo(3);
    }

    @Test
    void testOnPacketSentDifferentSpaces() {
        var ld = new QuicLossDetection();
        ld.onPacketSent(PacketNumberSpace.INITIAL, 0, true, 500);
        ld.onPacketSent(PacketNumberSpace.HANDSHAKE, 0, true, 600);
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 0, true, 1200);

        assertThat(ld.trackedPacketCount(PacketNumberSpace.INITIAL)).isEqualTo(1);
        assertThat(ld.trackedPacketCount(PacketNumberSpace.HANDSHAKE)).isEqualTo(1);
        assertThat(ld.trackedPacketCount(PacketNumberSpace.APPLICATION_DATA)).isEqualTo(1);
    }

    @Test
    void testOnAckReceivedRemovesAckedPackets() {
        var ld = new QuicLossDetection();
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 0, true, 1200);
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 1, true, 1200);
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 2, true, 1200);

        ld.onAckReceived(PacketNumberSpace.APPLICATION_DATA, 1, Set.of(0L, 1L), 0);

        // Packet 0 and 1 acked, packet 2 still tracked
        assertThat(ld.trackedPacketCount(PacketNumberSpace.APPLICATION_DATA)).isLessThanOrEqualTo(2);
    }

    @Test
    void testOnAckReceivedResetsPtoCount() {
        var ld = new QuicLossDetection();
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 0, true, 1200);
        ld.onPtoExpired();
        ld.onPtoExpired();
        assertThat(ld.ptoCount()).isEqualTo(2);

        ld.onAckReceived(PacketNumberSpace.APPLICATION_DATA, 0, Set.of(0L), 0);
        assertThat(ld.ptoCount()).isEqualTo(0);
    }

    @Test
    void testPacketThresholdLossDetection() {
        var ld = new QuicLossDetection();
        // Send packets 0..5
        for (long i = 0; i <= 5; i++) {
            ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, i, true, 1200);
        }

        // ACK packet 5 — packets 0, 1, 2 are more than K_PACKET_THRESHOLD below
        var lost = ld.onAckReceived(PacketNumberSpace.APPLICATION_DATA, 5,
                Set.of(5L), 0);

        // Packets 0, 1, 2 should be detected as lost (5-0=5 >= 3, 5-1=4 >= 3, 5-2=3 >= 3)
        assertThat(lost).contains(0L, 1L, 2L);
        // Packets 3, 4 should NOT be lost (5-3=2 < 3, 5-4=1 < 3)
        assertThat(lost).doesNotContain(3L, 4L);
    }

    @Test
    void testDetectLostPacketsNoLargestAcked() {
        var ld = new QuicLossDetection();
        ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, 0, true, 1200);

        var lost = ld.detectLostPackets(PacketNumberSpace.APPLICATION_DATA);
        assertThat(lost).isEmpty();
    }

    @Test
    void testComputePtoDefault() {
        var ld = new QuicLossDetection();
        long pto = ld.computePto(25);

        // PTO = smoothedRtt + max(4*rttVar, granularity) + maxAckDelay
        // = 333 + max(4*166, 1) + 25 = 333 + 664 + 25 = 1022
        assertThat(pto).isEqualTo(1022);
    }

    @Test
    void testComputePtoWithBackoff() {
        var ld = new QuicLossDetection();
        long pto0 = ld.computePto(25);

        ld.onPtoExpired();
        long pto1 = ld.computePto(25);
        assertThat(pto1).isEqualTo(pto0 * 2);

        ld.onPtoExpired();
        long pto2 = ld.computePto(25);
        assertThat(pto2).isEqualTo(pto0 * 4);
    }

    @Test
    void testPtoCountIncrements() {
        var ld = new QuicLossDetection();
        assertThat(ld.ptoCount()).isEqualTo(0);

        ld.onPtoExpired();
        assertThat(ld.ptoCount()).isEqualTo(1);

        ld.onPtoExpired();
        assertThat(ld.ptoCount()).isEqualTo(2);
    }

    @Test
    void testConstants() {
        assertThat(QuicLossDetection.K_PACKET_THRESHOLD).isEqualTo(3);
        assertThat(QuicLossDetection.K_TIME_THRESHOLD).isEqualTo(9.0 / 8.0);
        assertThat(QuicLossDetection.INITIAL_RTT_MS).isEqualTo(333);
        assertThat(QuicLossDetection.K_GRANULARITY_MS).isEqualTo(1);
    }

    @Test
    void testPacketNumberSpaceValues() {
        assertThat(PacketNumberSpace.values()).hasSize(3);
        assertThat(PacketNumberSpace.INITIAL).isNotNull();
        assertThat(PacketNumberSpace.HANDSHAKE).isNotNull();
        assertThat(PacketNumberSpace.APPLICATION_DATA).isNotNull();
    }

    @Test
    void testLostPacketsRemovedFromTracking() {
        var ld = new QuicLossDetection();
        for (long i = 0; i <= 5; i++) {
            ld.onPacketSent(PacketNumberSpace.APPLICATION_DATA, i, true, 1200);
        }

        ld.onAckReceived(PacketNumberSpace.APPLICATION_DATA, 5, Set.of(5L), 0);

        // After loss detection, lost packets should be removed
        // Only packets 3, 4 remain (5 was acked, 0-2 lost)
        assertThat(ld.trackedPacketCount(PacketNumberSpace.APPLICATION_DATA)).isEqualTo(2);
    }

    @Test
    void testRttSmoothingWithSecondSampleAndAckDelay() {
        var clock = new AtomicLong(0);
        var ld = new QuicLossDetection(clock::get);
        var space = PacketNumberSpace.APPLICATION_DATA;

        // First sample (15 ms) seeds smoothed_rtt = sample, rttvar = sample/2.
        ld.onPacketSent(space, 0, true, 10);              // sent(0) @ 0 ms
        clock.addAndGet(15_000_000L);                     // t = 15 ms
        ld.onAckReceived(space, 0, Set.of(0L), 0);        // sample 15 ms

        // Second sample (50 ms) exceeds minRtt + ackDelay (15 + 4), exercising
        // the ACK-delay subtraction and the 7/8 + 3/4 smoothing update:
        //   adjusted = 50 - 4 = 46
        //   rttvar   = (3*7 + |15 - 46|) / 4 = 13
        //   smoothed = (7*15 + 46) / 8 = 18
        ld.onPacketSent(space, 1, true, 10);              // sent(1) @ 15 ms
        clock.addAndGet(50_000_000L);                     // t = 65 ms
        ld.onAckReceived(space, 1, Set.of(1L), 4000);     // sample 50 ms, ack_delay 4 ms

        assertThat(ld.minRtt()).isEqualTo(15);
        assertThat(ld.latestRtt()).isEqualTo(50);
        assertThat(ld.rttVariance()).isEqualTo(13);
        assertThat(ld.smoothedRtt()).isEqualTo(18);
    }

    @Test
    void testTimeThresholdLossDetection() {
        var clock = new AtomicLong(0);
        var ld = new QuicLossDetection(clock::get);
        var space = PacketNumberSpace.APPLICATION_DATA;

        // Two 15 ms RTT samples arm the time threshold (RFC 9002 §6.1.2
        // requires ≥2 samples) and shrink 9/8*max(smoothed, latest) from
        // the 333 ms initial.
        ld.onPacketSent(space, 0, true, 10);              // sent(0) @ 0 ms
        clock.addAndGet(15_000_000L);                     // t = 15 ms
        ld.onAckReceived(space, 0, Set.of(0L), 0);        // sample 15 ms
        ld.onPacketSent(space, 1, true, 10);              // sent(1) @ 15 ms
        clock.addAndGet(15_000_000L);                     // t = 30 ms
        ld.onAckReceived(space, 1, Set.of(1L), 0);        // sample 15 ms

        // Packet 2 ages past the threshold while packet 3 stays fresh —
        // packet 2 is within 3 of the largest acked (4), so the TIME
        // threshold, not the packet threshold, is the deciding arm.
        ld.onPacketSent(space, 2, true, 10);              // sent(2) @ 30 ms
        clock.addAndGet(10_000_000L);                     // t = 40 ms
        ld.onPacketSent(space, 3, true, 10);              // sent(3) @ 40 ms
        clock.addAndGet(1_000_000L);                      // t = 41 ms
        ld.onPacketSent(space, 4, true, 10);              // sent(4) @ 41 ms

        // Packet 4 is acked in the same instant — its RTT sample is the
        // 1 ms floor, so max(smoothed, latest) stays at the smoothed 13 ms:
        //   s1: smoothed = 15, rttvar = 7               (first sample seeds)
        //   s2: smoothed = (7*15 + 15) / 8 = 15, rttvar = (3*7 + 0) / 4 = 5
        //   s3 = 1: adjusted = 1 (not > minRtt), rttvar = (3*5 + |15 - 1|) / 4 = 7,
        //        smoothed = (7*15 + 1) / 8 = 13
        //   timeThreshold = 9/8 * max(13, 1) = 14 ms
        // At t = 41 ms packet 2 is only 11 ms old — nothing is lost yet,
        // and the loss-time candidate (sent(2) + 14 ms = 44 ms) is recorded
        // (the not-lost arm).
        var lostNow = ld.onAckReceived(space, 4, Set.of(4L), 0);
        assertThat(lostNow).isEmpty();

        // A second detection pass (the granularity / PTO timer) 7 ms later,
        // t = 48 ms: packet 2 has aged 18 ms ≥ 14 ms — lost; packet 3 has
        // aged only 8 ms < 14 ms — still tracked.
        clock.addAndGet(7_000_000L);                      // t = 48 ms
        var lost = ld.detectLostPackets(space);

        assertThat(lost).containsExactly(2L);
    }
}
