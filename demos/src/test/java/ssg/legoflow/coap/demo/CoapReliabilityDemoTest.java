package ssg.legoflow.coap.demo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link CoapReliabilityDemo} and verifies the RFC 7252 §4.2
 * reliable-delivery contract: loss recovery through CON retransmission
 * with exponential backoff, and bounded failure (never a hang) when the
 * retransmit budget is exhausted.
 *
 * @since 0.2.0
 */
@Timeout(120)
class CoapReliabilityDemoTest {

    @Test
    void testAllFeatures() throws Exception {
        // Given: a demo that runs a GET through a loss-injecting send-side
        // sink against an in-house CoAP server on an ephemeral loopback port
        var results = CoapReliabilityDemo.runAll();

        // Then: scenario 1 — the dropped first two datagrams are recovered
        // by the retransmit loop and the payload arrives
        assertThat(results.recoveredPayloadReceived())
                .as("the loss-recovered GET must return the served payload")
                .isTrue();
        assertThat(results.recoveredDatagramsSent())
                .as("initial CON + two retransmissions")
                .isEqualTo(3);
        assertThat(results.recoveredDatagramsDropped())
                .as("the injected loss drops exactly the first two datagrams")
                .isEqualTo(2);

        // Then: scenario 2 — total loss fails fast with the budget message,
        // bounded well under any hang
        assertThat(results.totalLossTimedOut())
                .as("a silent server must fail the request after the retransmit budget")
                .isTrue();
        assertThat(results.totalLossRetransmits())
                .isEqualTo(CoapReliabilityDemo.MAX_RETRANSMIT);
        assertThat(results.totalLossElapsedMs())
                .as("at 200 ms initial timeout with doubling backoff the budget is ~1.4 s")
                .isBetween(1200L, 10_000L);
    }
}
