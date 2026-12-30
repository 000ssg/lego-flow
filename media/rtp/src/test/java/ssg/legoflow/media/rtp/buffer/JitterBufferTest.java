package ssg.legoflow.media.rtp.buffer;

import org.junit.jupiter.api.Test;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link JitterBuffer}.
 */
class JitterBufferTest {

    @Test
    void testInsertAndPollInOrder() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        buffer.insert(makePacket(3));

        assertThat(buffer.size()).isEqualTo(3);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(1);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(2);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(3);
        assertThat(buffer.poll()).isEmpty();
    }

    @Test
    void testReorderOutOfSequence() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(3));
        buffer.insert(makePacket(2));

        // First packet should be seq=1
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(1);
        // seq=2 should be next
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(2);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(3);
    }

    @Test
    void testDuplicateDetection() {
        var buffer = new JitterBuffer();
        assertThat(buffer.insert(makePacket(1))).isEqualTo(JitterBuffer.InsertResult.ACCEPTED);
        assertThat(buffer.insert(makePacket(1))).isEqualTo(JitterBuffer.InsertResult.DUPLICATE);
        assertThat(buffer.duplicateCount()).isEqualTo(1);
        assertThat(buffer.size()).isEqualTo(1);
    }

    @Test
    void testLatePacketDetection() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        buffer.poll(); // consume seq=1
        buffer.poll(); // consume seq=2

        // seq=1 is now late
        assertThat(buffer.insert(makePacket(1))).isEqualTo(JitterBuffer.InsertResult.LATE);
        assertThat(buffer.latePacketCount()).isEqualTo(1);
    }

    @Test
    void testCapacityOverflow() {
        var buffer = new JitterBuffer(3, 20, 200);
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        buffer.insert(makePacket(3));
        assertThat(buffer.size()).isEqualTo(3);

        // This should cause oldest to be dropped
        buffer.insert(makePacket(4));
        assertThat(buffer.size()).isEqualTo(3);
        assertThat(buffer.overflowCount()).isEqualTo(1);
    }

    @Test
    void testSkipGap() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.poll(); // consume seq=1, now expects seq=2

        // Insert seq=5, gap of 2-4
        buffer.insert(makePacket(5));
        // poll won't return it because it expects 2
        assertThat(buffer.poll()).isEmpty();

        // skip should return seq=5
        assertThat(buffer.skip()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(5);
    }

    @Test
    void testClear() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        assertThat(buffer.size()).isEqualTo(2);

        buffer.clear();
        assertThat(buffer.size()).isZero();
        assertThat(buffer.poll()).isEmpty();
    }

    @Test
    void testAdaptiveDelay() {
        var buffer = new JitterBuffer(100, 20, 200);
        assertThat(buffer.adaptiveDelayMs()).isEqualTo(20);

        // High jitter should increase delay
        for (int i = 0; i < 100; i++) {
            buffer.adaptDelay(100.0);
        }
        assertThat(buffer.adaptiveDelayMs()).isGreaterThan(20);
    }

    @Test
    void testAdaptiveDelayBounded() {
        var buffer = new JitterBuffer(100, 20, 200);

        // Extremely high jitter should not exceed max
        for (int i = 0; i < 1000; i++) {
            buffer.adaptDelay(10000.0);
        }
        assertThat(buffer.adaptiveDelayMs()).isLessThanOrEqualTo(200);
    }

    @Test
    void testSequenceWrapAround() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(65534));
        buffer.insert(makePacket(65535));
        buffer.insert(makePacket(0)); // wrap around
        buffer.insert(makePacket(1));

        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(65534);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(65535);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(0);
        assertThat(buffer.poll()).isPresent().get()
                .extracting(p -> p.header().sequenceNumber()).isEqualTo(1);
    }

    @Test
    void testStatistics() {
        var buffer = new JitterBuffer();
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        buffer.insert(makePacket(2)); // duplicate
        buffer.poll();
        buffer.poll();

        assertThat(buffer.totalReceived()).isEqualTo(3);
        assertThat(buffer.totalPlayed()).isEqualTo(2);
        assertThat(buffer.duplicateCount()).isEqualTo(1);
    }

    @Test
    void testCapacityAndDefaults() {
        var buffer = new JitterBuffer();
        assertThat(buffer.capacity()).isEqualTo(JitterBuffer.DEFAULT_CAPACITY);

        var custom = new JitterBuffer(10, 5, 50);
        assertThat(custom.capacity()).isEqualTo(10);
    }

    @Test
    void testInvalidConstructorParams() {
        assertThatThrownBy(() -> new JitterBuffer(0, 20, 200))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JitterBuffer(100, -1, 200))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JitterBuffer(100, 200, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testPollEmptyBuffer() {
        var buffer = new JitterBuffer();
        assertThat(buffer.poll()).isEmpty();
        assertThat(buffer.skip()).isEmpty();
    }

    // ---- Interarrival jitter (RFC 3550 A.8) ----
    //
    // The estimate is a pure function of the (arrival, RTP-timestamp) pairs,
    // so the clock is pinned with an explicit LongSupplier seam — no sleeps,
    // exact expected values. Media clock 8000 Hz => 20 ms = 160 ticks.

    @Test
    void testInterarrivalJitterEstimateRfcA8() {
        var clock = new AtomicLong(0);
        var buffer = new JitterBuffer(100, 20, 200, 8000, clock::get);

        // p1: baseline (no estimate yet)
        clock.set(0);
        buffer.insert(rtpAt(0, 0));
        assertThat(buffer.jitter()).isZero();

        // p2: on time (Δarrival = 160 ticks = Δtimestamp) => d = 0, J stays 0
        clock.set(20_000_000L);
        buffer.insert(rtpAt(1, 160));
        assertThat(buffer.jitter()).isZero();

        // p3: arrives 4 ms LATE => Δarrival = 192 ticks, Δtimestamp = 160, d = 32
        // J = (32 - 0) / 16 = 2.0
        clock.set(44_000_000L);
        buffer.insert(rtpAt(2, 320));
        assertThat(buffer.jitter()).isEqualTo(2);

        // p4: late again => J = 2 + (32 - 2) / 16 = 3.875, sampled 3
        clock.set(68_000_000L);
        buffer.insert(rtpAt(3, 480));
        assertThat(buffer.jitter()).isEqualTo(3);

        // p5: on time => d = 0 => J = 3.875 * 15/16 = 3.62, sampled 3
        clock.set(88_000_000L);
        buffer.insert(rtpAt(4, 640));
        assertThat(buffer.jitter()).isEqualTo(3);
    }

    @Test
    void testJitterConvergesToDeviation() {
        var clock = new AtomicLong(0);
        var buffer = new JitterBuffer(100, 20, 200, 8000, clock::get);
        buffer.insert(rtpAt(0, 0));
        // Sustained 4 ms deviation: each interval is 24 ms = 192 ticks,
        // Δtimestamp = 160 ticks, so d = 32 every arrival.
        // J_n = 32 * (1 - (15/16)^n) -> ~31.5 after 64 arrivals.
        for (int i = 1; i <= 64; i++) {
            clock.set(24_000_000L * i);
            buffer.insert(rtpAt(i, 160L * i));
        }
        assertThat(buffer.jitter()).isGreaterThanOrEqualTo(31);
    }

    @Test
    void testEarlyArrivalUsesAbsoluteDeviation() {
        var clock = new AtomicLong(0);
        var buffer = new JitterBuffer(100, 20, 200, 8000, clock::get);
        clock.set(0);
        buffer.insert(rtpAt(0, 0));
        clock.set(20_000_000L);
        buffer.insert(rtpAt(1, 160));
        // p3 arrives 4 ms EARLY: d = |(-32) - ...| = 32 (same as late)
        clock.set(36_000_000L);
        buffer.insert(rtpAt(2, 320));
        assertThat(buffer.jitter()).isEqualTo(2);
    }

    @Test
    void testJitterDisabledWithoutClockRate() {
        var buffer = new JitterBuffer(100, 20, 200);
        buffer.insert(makePacket(1));
        buffer.insert(makePacket(2));
        buffer.insert(makePacket(3));
        assertThat(buffer.clockRateHz()).isZero();
        assertThat(buffer.jitter()).isZero();
    }

    @Test
    void testClearResetsJitterState() {
        var clock = new AtomicLong(0);
        var buffer = new JitterBuffer(100, 20, 200, 8000, clock::get);
        clock.set(0);
        buffer.insert(rtpAt(0, 0));
        clock.set(24_000_000L); // 24 ms apart: ΔA = 192 ticks, ΔS = 160 => d = 32, J = 2
        buffer.insert(rtpAt(1, 160));
        assertThat(buffer.jitter()).isEqualTo(2);

        buffer.clear();
        assertThat(buffer.jitter()).isZero();

        // After clear, estimation restarts: first packet is a new baseline
        clock.set(100_000_000L);
        buffer.insert(rtpAt(10, 1600));
        assertThat(buffer.jitter()).isZero();
        clock.set(120_000_000L); // on time => d = 0
        buffer.insert(rtpAt(11, 1760));
        assertThat(buffer.jitter()).isZero();
    }

    @Test
    void testLikeCopiesConfiguration() {
        var template = new JitterBuffer(64, 30, 150, 90000);
        var copy = JitterBuffer.like(template);
        assertThat(copy.capacity()).isEqualTo(64);
        assertThat(copy.clockRateHz()).isEqualTo(90000);
        assertThat(copy.adaptiveDelayMs()).isEqualTo(30);
    }

    private static RtpPacket rtpAt(int seq, long timestamp) {
        return RtpPacket.of(0, seq, timestamp, 0x12345678L, new byte[]{(byte) seq});
    }

    private static RtpPacket makePacket(int seq) {
        return RtpPacket.of(0, seq, seq * 160L, 0x12345678L, new byte[]{(byte) seq});
    }
}
