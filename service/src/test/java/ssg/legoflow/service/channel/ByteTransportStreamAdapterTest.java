package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link ByteTransportStreamAdapter} — the stream seam a
 * stream-oriented protocol core plugs into the DP/DF/service transport
 * branch. Round-trips over an in-memory transport pair; no sockets.
 */
class ByteTransportStreamAdapterTest {

    private static InMemoryByteTransport[] pair() {
        return InMemoryByteTransport.createPair();
    }

    @Test
    void testReadRoundTrip() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var in = adapter.getInputStream();

        transports[1].send(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));

        var buf = new byte[5];
        int n = in.read(buf, 0, 5);
        assertThat(n).isEqualTo(5);
        assertThat(new String(buf, StandardCharsets.UTF_8)).isEqualTo("hello");
    }

    @Test
    void testSingleByteRead() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var in = adapter.getInputStream();

        transports[1].send(ByteBuffer.wrap(new byte[]{0x01, 0x02}));

        assertThat(in.read()).isEqualTo(0x01);
        assertThat(in.read()).isEqualTo(0x02);
    }

    @Test
    void testOrderingPreserved() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var in = adapter.getInputStream();

        for (int i = 0; i < 5; i++) {
            transports[1].send(ByteBuffer.wrap(
                    ("chunk" + i + "-").getBytes(StandardCharsets.UTF_8)));
        }

        var sb = new StringBuilder();
        var buf = new byte[7];
        for (int i = 0; i < 5; i++) {
            int n = 0;
            while (n < 7) {
                n += in.read(buf, n, 7 - n);
            }
            sb.append(new String(buf, 0, 7, StandardCharsets.UTF_8));
        }
        assertThat(sb.toString()).isEqualTo("chunk0-chunk1-chunk2-chunk3-chunk4-");
    }

    @Test
    void testWriteRoundTrip() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var out = adapter.getOutputStream();

        out.write("world".getBytes(StandardCharsets.UTF_8));
        out.flush();

        var buf = new byte[5];
        int n = transports[1].receiveWithTimeout(ByteBuffer.wrap(buf), 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(5);
        assertThat(new String(buf, StandardCharsets.UTF_8)).isEqualTo("world");
    }

    @Test
    void testReadTimeoutThrowsSocketTimeoutException() {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 200);
        var in = adapter.getInputStream();

        assertThatThrownBy(() -> {
            var buf = new byte[1];
            in.read(buf, 0, 1);
        }).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    void testReadAfterCloseReturnsEof() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var in = adapter.getInputStream();
        adapter.close();

        var buf = new byte[1];
        assertThat(in.read(buf, 0, 1)).isEqualTo(-1);
    }

    @Test
    void testWriteAfterCloseThrows() {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        var out = adapter.getOutputStream();
        adapter.close();

        assertThatThrownBy(() -> out.write('x')).isInstanceOf(IOException.class);
    }

    @Test
    void testCloseClosesTransport() {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 1000);
        assertThat(adapter.isOpen()).isTrue();
        adapter.close();
        assertThat(adapter.isOpen()).isFalse();
        assertThat(transports[0].isOpen()).isFalse();
    }

    @Test
    void testZeroLengthReadReturnsZero() throws Exception {
        var transports = pair();
        var adapter = new ByteTransportStreamAdapter(transports[0], 200);
        var in = adapter.getInputStream();
        var probe = new byte[0];

        // InputStream contract: read(b, off, 0) is a no-op returning 0 —
        // JDK 25's InputStream.readNBytes performs exactly this probe read
        // after its final data read; it must never surface as a timeout.
        assertThat(in.read(probe, 0, 0)).isEqualTo(0);
        transports[1].send(ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8)));
        assertThat(in.read(probe, 0, 0)).isEqualTo(0);
        adapter.close();
        assertThat(in.read(probe, 0, 0)).isEqualTo(0);
    }

    @Test
    void testNonPositiveTimeoutRejected() {
        var transports = pair();
        assertThatThrownBy(() -> new ByteTransportStreamAdapter(transports[0], 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
