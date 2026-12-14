package ssg.legoflow.messaging.amqp.client;

import org.junit.jupiter.api.Test;
import ssg.legoflow.messaging.amqp.common.AmqpException;
import ssg.legoflow.messaging.amqp.transport.InMemoryTransport;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for the bounded AMQP client handshake.
 *
 * <p>Before the fix, the header/SASL/Open exchange was unbounded, and a
 * 5 s transport timeout was misread as a closed transport ("Transport
 * closed") on a silent-but-alive peer. The handshake must now fail with a
 * timeout within {@code connectTimeout} and treat peer silence as
 * wait-out-until-deadline.
 */
class AmqpClientConnectTimeoutTest {

    @Test
    void connectTimesOutOnSilentPeer() {
        var pair = InMemoryTransport.createPair();
        var client = new AmqpClient(ClientConfig.builder()
                .host("localhost")
                .port(5672)
                .containerId("connect-timeout-test")
                .connectTimeout(Duration.ofMillis(500))
                .build());
        long start = System.nanoTime();
        assertThatThrownBy(() -> client.connect(pair[1]))
                .isInstanceOf(AmqpException.class)
                .hasMessageContaining("timed out");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                .describedAs("handshake must be bounded by connectTimeout")
                .isLessThan(5_000);
    }

    @Test
    void closedPeerIsReportedAsSaslUnsupported() {
        // A peer that dies right after the SASL header looks like a server
        // that does not support SASL-first — the connect must fail with the
        // protocol-rejection message, not hang and not report a timeout.
        var pair = InMemoryTransport.createPair();
        pair[0].close();
        var client = new AmqpClient(ClientConfig.builder()
                .host("localhost")
                .port(5672)
                .containerId("connect-closed-test")
                .connectTimeout(Duration.ofSeconds(10))
                .build());
        assertThatThrownBy(() -> client.connect(pair[1]))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("SASL-first");
    }
}
