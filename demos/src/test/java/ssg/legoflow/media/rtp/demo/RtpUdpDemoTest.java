package ssg.legoflow.media.rtp.demo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link RtpUdpDemo} and verifies the RFC 3550 wire path: RTP media
 * packets delivered over a real UDP channel pair through the receiver's
 * decode → collision check → jitter-buffer path, remote participant
 * registration in the session, and the SR/RR RTCP exchange over the RTCP
 * channel (+1 port).
 *
 * <p>Latches run the D-38 30 s scale; the class backstop outlasts a single
 * stall regime.
 *
 * @since 0.2.0
 */
@Timeout(120)
class RtpUdpDemoTest {

    @Test
    void testAllFeatures() throws Exception {
        // Given: two loopback peers with paired RTP/RTCP UDP port bindings
        var results = RtpUdpDemo.runAll();

        // Then: every RTP packet arrives over the wire, undamaged
        assertThat(results.packetsSent())
                .isEqualTo(RtpUdpDemo.PACKET_COUNT);
        assertThat(results.packetsReceived())
                .as("every RTP packet must arrive and pass the jitter buffer")
                .isEqualTo(RtpUdpDemo.PACKET_COUNT);
        assertThat(results.payloadMismatches())
                .isZero();

        // Then: the session registered the remote sender as a participant
        assertThat(results.remoteParticipantRegistered())
                .as("B's session must hold a participant for A's SSRC")
                .isTrue();

        // Then: the RTCP feedback loop ran over the RTCP channel
        assertThat(results.senderReportReceived())
                .as("B must decode A's SR over the RTCP channel")
                .isTrue();
        assertThat(results.receiverReportReceived())
                .as("A must decode B's RR over the RTCP channel")
                .isTrue();
        assertThat(results.rrCumulativeLost())
                .as("nothing was lost on loopback")
                .isZero();
        assertThat(results.rrHighestSequenceNumber())
                .as("the RR must report the last sequence number seen")
                .isEqualTo(RtpUdpDemo.PACKET_COUNT - 1);
    }
}
