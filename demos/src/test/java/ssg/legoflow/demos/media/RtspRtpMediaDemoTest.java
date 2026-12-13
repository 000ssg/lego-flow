package ssg.legoflow.demos.media;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link RtspRtpMediaDemo} and verifies the full control/media
 * composition: the RTSP session lifecycle succeeds and each PLAY phase
 * carries its real RTP packet flow through the client's receiver.
 *
 * @since 0.2.0
 */
@Timeout(120)
class RtspRtpMediaDemoTest {

    @Test
    void testAllFeatures() throws Exception {
        // Given: an RTSP server with a media source and a client whose RTP
        // receive path is bound
        var results = RtspRtpMediaDemo.runAll();

        // Then: the RTSP control session
        assertThat(results.describeOk())
                .as("DESCRIBE must return the SDP with the RTP/AVP media")
                .isTrue();
        assertThat(results.setupOk())
                .as("SETUP must negotiate the transport for the client port pair")
                .isTrue();
        assertThat(results.playOk()).as("PLAY must succeed").isTrue();
        assertThat(results.pauseOk()).as("PAUSE must succeed").isTrue();
        assertThat(results.resumeOk()).as("the resumed PLAY must succeed").isTrue();
        assertThat(results.teardownOk()).as("TEARDOWN must succeed").isTrue();

        // Then: the RTP media flow ran on each PLAY phase
        assertThat(results.phase1Packets())
                .as("all phase-1 RTP packets must arrive through the receiver")
                .isEqualTo(RtspRtpMediaDemo.PACKETS_PER_PHASE);
        assertThat(results.phase2Packets())
                .as("all phase-2 RTP packets must arrive through the receiver")
                .isEqualTo(RtspRtpMediaDemo.PACKETS_PER_PHASE);
    }
}
