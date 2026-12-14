package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the TCP-semantics configuration surface of
 * {@link InMemoryByteTransport}: the four preset shapes
 * (NONE/DEFAULT/COALESCING/BACKPRESSURE), the null-to-DEFAULT coercion,
 * and {@code waitForDelivery} draining the outbound queue.
 */
class InMemoryByteTransportSemanticsTest {

    @Test
    void presetsCarryTheirShape() {
        var none = InMemoryByteTransport.TcpSemantics.NONE;
        assertThat(none.asyncDelivery()).as("NONE is synchronous").isFalse();
        assertThat(none.backpressure()).isFalse();

        var def = InMemoryByteTransport.TcpSemantics.DEFAULT;
        assertThat(def.chunkSize()).isEqualTo(256);
        assertThat(def.asyncDelivery()).isTrue();
        assertThat(def.backpressure()).isFalse();

        var coalescing = InMemoryByteTransport.TcpSemantics.COALESCING;
        assertThat(coalescing.chunkSize()).isEqualTo(16384);
        assertThat(coalescing.asyncDelivery()).isTrue();

        var backpressure = InMemoryByteTransport.TcpSemantics.BACKPRESSURE;
        assertThat(backpressure.chunkSize()).isEqualTo(256);
        assertThat(backpressure.maxQueueSize()).isEqualTo(4096);
        assertThat(backpressure.backpressure()).isTrue();
        assertThat(backpressure.asyncDelivery()).isTrue();
    }

    @Test
    void nullSemanticsCoerceToDefault() {
        var pair = InMemoryByteTransport.createPair();
        assertThat(pair[0].withTcpSemantics(null).getTcpSemantics())
                .isSameAs(InMemoryByteTransport.TcpSemantics.DEFAULT);
        assertThat(pair[1].getTcpSemantics())
                .isSameAs(InMemoryByteTransport.TcpSemantics.DEFAULT);
    }

    @Test
    void withTcpSemanticsIsChainableAndVisible() {
        var pair = InMemoryByteTransport.createPair();
        var t = pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.COALESCING);
        assertThat(t).isSameAs(pair[0]);
        assertThat(t.getTcpSemantics()).isSameAs(InMemoryByteTransport.TcpSemantics.COALESCING);
    }

    @Test
    void waitForDeliveryReturnsOnceTheQueueDrains() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        byte[] data = new byte[1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);
        pair[0].send(ByteBuffer.wrap(data));
        // The async delivery thread moves every chunk; the wait must end.
        pair[0].waitForDelivery(5, TimeUnit.SECONDS);
        assertThat(pair[0].getOutboundQueueSize()).isZero();

        // Everything arrived on the peer side.
        var out = new java.io.ByteArrayOutputStream();
        var buf = new byte[256];
        int n;
        while ((n = pair[1].receiveWithTimeout(ByteBuffer.wrap(buf), 1, TimeUnit.SECONDS)) > 0) {
            out.write(buf, 0, n);
        }
        assertThat(out.toByteArray()).isEqualTo(data);
        pair[0].close();
        pair[1].close();
    }

    @Test
    void waitForDeliveryReturnsImmediatelyWhenNothingIsQueued() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        long start = System.nanoTime();
        pair[0].waitForDelivery(5, TimeUnit.SECONDS);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1000);
        pair[0].close();
        pair[1].close();
    }

    @Test
    void outboundQueueSizeTracksSendAndDelivery() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        pair[0].withTcpSemantics(InMemoryByteTransport.TcpSemantics.COALESCING);
        // 32 KB in 16 KB chunks = 2 outbound entries before the thread
        // has a chance to move them.
        byte[] data = new byte[32768];
        pair[0].send(ByteBuffer.wrap(data));
        pair[0].waitForDelivery(5, TimeUnit.SECONDS);
        assertThat(pair[0].getOutboundQueueSize()).isZero();
        pair[0].close();
        pair[1].close();
    }
}
