package ssg.legoflow.ftp.transport;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.channel.ByteTransport;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the FTP in-memory transport pair (enforce_dpdf 4.2: this test
 * previously exercised the generic {@code InMemoryTransport} and never the
 * classes under test).
 */
class InMemoryFtpTransportTest {

    @Test
    void testCreatePair() {
        var pair = InMemoryFtpTransport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0]).isInstanceOf(FtpTransport.class);
        assertThat(pair[1]).isInstanceOf(FtpTransport.class);
        assertThat(pair[0].isOpen()).isTrue();
        assertThat(pair[1].isOpen()).isTrue();
    }

    @Test
    void testSendReceive() {
        var pair = InMemoryFtpTransport.createPair();
        byte[] data = {1, 2, 3, 4, 5};
        pair[0].send(ByteBuffer.wrap(data));

        ByteBuffer buf = ByteBuffer.allocate(10);
        int n = pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
        buf.flip();
        assertThat(n).isEqualTo(5);
        byte[] out = new byte[buf.remaining()];
        buf.get(out);
        assertThat(out).isEqualTo(data);
    }

    /**
     * Multi-chunk ordering: several chunks sent back-to-back must arrive
     * in order — the regression the four-queue D-5 wiring guards against
     * (a shared two-queue wiring reorders chunks under the async delivery
     * thread and a concurrent reader).
     */
    @Test
    void testMultiChunkOrderPreserved() {
        var pair = InMemoryFtpTransport.createPair();
        var expected = new ByteArrayOutputStream();
        for (int i = 0; i < 50; i++) {
            byte[] chunk = new byte[128];
            java.util.Arrays.fill(chunk, (byte) i);
            expected.writeBytes(chunk);
            pair[0].send(ByteBuffer.wrap(chunk));
        }

        var received = new ByteArrayOutputStream();
        var buf = ByteBuffer.allocate(4096);
        long deadline = System.currentTimeMillis() + 5000;
        while (received.size() < expected.size() && System.currentTimeMillis() < deadline) {
            int n = pair[1].receiveWithTimeout(buf, 250, TimeUnit.MILLISECONDS);
            if (n > 0) {
                buf.flip();
                byte[] out = new byte[buf.remaining()];
                buf.get(out);
                received.writeBytes(out);
                buf.clear();
            }
        }
        assertThat(received.size()).isEqualTo(expected.size());
        assertThat(received.toByteArray()).isEqualTo(expected.toByteArray());
    }

    /** The transport is a plain ByteTransport — the service-module stream adapter works on it. */
    @Test
    void testIsByteTransport() {
        var pair = InMemoryFtpTransport.createPair();
        assertThat((ByteTransport) pair[0]).isNotNull();
    }
}
