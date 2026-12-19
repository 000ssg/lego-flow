package ssg.legoflow.service.channel;

import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.TimeUnit;

/**
 * Tests for {@link PipelineByteTransport} ring buffer.
 */
class PipelineByteTransportRingBufferTest {

    private PipelineByteTransport transport;
    private DataChannel channel;

    @BeforeEach
    void setUp() {
        channel = new TestDataChannel();
        transport = new PipelineByteTransport(channel);
    }

    @AfterEach
    void tearDown() {
        transport.close();
    }

    @Test
    @DisplayName("Basic send and receive")
    void testBasicSendReceive() {
        byte[] data = "hello".getBytes();
        transport.send(ByteBuffer.wrap(data));
        transport.onRead(channel, transport.getOutboundQueue());

        ByteBuffer received = ByteBuffer.allocate(10);
        int n = transport.receiveWithTimeout(received, 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(5);
        received.flip();
        assertThat(new String(received.array(), 0, 5)).isEqualTo("hello");
    }

    @Test
    @DisplayName("No data leakage between connections — each connection has its own ring buffer")
    void testNoDataLeakageBetweenConnections() throws Exception {
        byte[] conn1Data = "connection-1-data".getBytes();
        byte[] conn2Data = "connection-2-data".getBytes();

        // Each connection gets its own transport instance with its own ring buffer
        DataChannel channel1 = new TestDataChannel();
        DataChannel channel2 = new TestDataChannel();
        PipelineByteTransport transport1 = new PipelineByteTransport(channel1);
        PipelineByteTransport transport2 = new PipelineByteTransport(channel2);

        try {
            // Connection 1 sends and receives
            transport1.send(ByteBuffer.wrap(conn1Data));
            transport1.onRead(channel1, transport1.getOutboundQueue());
            ByteBuffer received1 = ByteBuffer.allocate(20);
            int n1 = transport1.receiveWithTimeout(received1, 1, TimeUnit.SECONDS);
            assertThat(n1).isEqualTo(17);
            received1.flip();
            assertThat(new String(received1.array(), 0, 17)).isEqualTo("connection-1-data");

            // Connection 2 sends and receives — must NOT see connection 1's data
            transport2.send(ByteBuffer.wrap(conn2Data));
            transport2.onRead(channel2, transport2.getOutboundQueue());
            ByteBuffer received2 = ByteBuffer.allocate(20);
            int n2 = transport2.receiveWithTimeout(received2, 1, TimeUnit.SECONDS);
            assertThat(n2).isEqualTo(17);
            received2.flip();
            assertThat(new String(received2.array(), 0, 17)).isEqualTo("connection-2-data");
        } finally {
            transport1.close();
            transport2.close();
        }
    }

    @Test
    @DisplayName("Buffer wrap-around handled correctly")
    void testBufferWrapAround() {
        int bufferSize = 65536;
        byte[] fillData = new byte[bufferSize - 100];
        for (int i = 0; i < fillData.length; i++) {
            fillData[i] = (byte) (i % 256);
        }
        transport.send(ByteBuffer.wrap(fillData));
        transport.onRead(channel, transport.getOutboundQueue());

        // Read most of it to create wrapped state
        ByteBuffer partial = ByteBuffer.allocate(bufferSize - 200);
        transport.receiveWithTimeout(partial, 1, TimeUnit.SECONDS);

        // Now send more data - this should trigger compaction
        byte[] newData = "after-compact".getBytes();
        transport.send(ByteBuffer.wrap(newData));
        transport.onRead(channel, transport.getOutboundQueue());

        // Read all remaining data (remaining 100 bytes from first send + 13 from second)
        ByteBuffer remaining = ByteBuffer.allocate(200);
        int n = transport.receiveWithTimeout(remaining, 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(113);
        remaining.flip();
        // Skip the 100 bytes we already read, verify the new data
        byte[] result = new byte[n];
        remaining.get(result);
        assertThat(new String(result, 100, 13)).isEqualTo("after-compact");
    }

    @Test
    @DisplayName("Multiple sends then single receive")
    void testMultipleSendsSingleReceive() {
        transport.send(ByteBuffer.wrap("part1".getBytes()));
        transport.onRead(channel, transport.getOutboundQueue());
        transport.send(ByteBuffer.wrap("part2".getBytes()));
        transport.onRead(channel, transport.getOutboundQueue());
        transport.send(ByteBuffer.wrap("part3".getBytes()));
        transport.onRead(channel, transport.getOutboundQueue());

        ByteBuffer received = ByteBuffer.allocate(20);
        int n = transport.receiveWithTimeout(received, 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(15);
        received.flip();
        assertThat(new String(received.array(), 0, 15)).isEqualTo("part1part2part3");
    }

    @Test
    @DisplayName("Partial receive followed by more data")
    void testPartialReceiveThenMoreData() {
        transport.send(ByteBuffer.wrap("hello-world".getBytes()));
        transport.onRead(channel, transport.getOutboundQueue());

        // Partial receive
        ByteBuffer partial = ByteBuffer.allocate(5);
        int n1 = transport.receiveWithTimeout(partial, 1, TimeUnit.SECONDS);
        assertThat(n1).isEqualTo(5);
        partial.flip();
        assertThat(new String(partial.array())).isEqualTo("hello");

        // Send more data
        transport.send(ByteBuffer.wrap("-continued".getBytes()));
        transport.onRead(channel, transport.getOutboundQueue());

        // Receive remaining (world + continued = 16)
        ByteBuffer rest = ByteBuffer.allocate(20);
        int n2 = transport.receiveWithTimeout(rest, 1, TimeUnit.SECONDS);
        assertThat(n2).isEqualTo(16);
        rest.flip();
        byte[] result = new byte[n2];
        rest.get(result);
        String received = new String(result);
        assertThat(received).isEqualTo("-world-continued");
    }

    @Test
    @DisplayName("Burst larger than the initial buffer is not dropped (grows)")
    void testBurstLargerThanInitialBuffer() {
        // Two 35 KB chunks (like two 32 KB SSH channel-data packets) exceed
        // the 64 KB initial buffer once a prior chunk is still queued behind
        // a busy consumer. The old fixed ring silently dropped the second
        // chunk — silent data loss that desynchronized the peer's crypto.
        byte[] first = new byte[35_000];
        byte[] second = new byte[35_000];
        for (int i = 0; i < first.length; i++) {
            first[i] = (byte) (i % 251);
            second[i] = (byte) ((i + 12345) % 251);
        }

        transport.onRead(channel, ByteBuffer.wrap(first));
        transport.onRead(channel, ByteBuffer.wrap(second));
        assertThat(transport.peek()).isEqualTo(70_000);

        var all = ByteBuffer.allocate(70_000);
        while (all.hasRemaining()) {
            int n = transport.receiveWithTimeout(all, 1, TimeUnit.SECONDS);
            assertThat(n).isPositive();
        }
        all.flip();
        var expected = new byte[70_000];
        System.arraycopy(first, 0, expected, 0, first.length);
        System.arraycopy(second, 0, expected, first.length, second.length);
        var actual = new byte[70_000];
        all.get(actual);
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    @DisplayName("Protocol-sized initial ring grows on demand (small start, larger burst)")
    void testSmallInitialRingGrowsOnDemand() {
        // One-shot connections construct with a protocol-sized initial
        // ring (DNS-over-TCP starts at 4 KB — run 136373492986): the
        // growth semantics must be identical to the 64 KB default — a
        // burst past the initial ring doubles on demand, nothing drops.
        var smallChannel = new TestDataChannel();
        var small = new PipelineByteTransport(smallChannel, 1024);
        try {
            byte[] burst = new byte[4096];
            for (int i = 0; i < burst.length; i++) {
                burst[i] = (byte) (i % 251);
            }
            small.onRead(smallChannel, ByteBuffer.wrap(burst));
            assertThat(small.peek()).isEqualTo(4096);

            var all = ByteBuffer.allocate(4096);
            while (all.hasRemaining()) {
                assertThat(small.receiveWithTimeout(all, 1, TimeUnit.SECONDS)).isPositive();
            }
            all.flip();
            var actual = new byte[4096];
            all.get(actual);
            assertThat(actual).isEqualTo(burst);
        } finally {
            small.close();
        }
    }

    @Test
    @DisplayName("Initial ring capacity validation (1..MAX_INBOUND)")
    void testInitialRingCapacityValidation() {
        assertThatThrownBy(() -> new PipelineByteTransport(new TestDataChannel(), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PipelineByteTransport(new TestDataChannel(), -1))
                .isInstanceOf(IllegalArgumentException.class);
        // past the 4 MB growth cap — a burst that large is a stalled or
        // abusive peer, never a workload
        assertThatThrownBy(() -> new PipelineByteTransport(new TestDataChannel(), 8 * 1024 * 1024))
                .isInstanceOf(IllegalArgumentException.class);
        // valid: the 1-byte floor and the 4 KB DNS one-shot start
        var one = new PipelineByteTransport(new TestDataChannel(), 1);
        var dns = new PipelineByteTransport(new TestDataChannel(), 4096);
        one.close();
        dns.close();
    }

    @Test
    @DisplayName("Rapid send/receive cycling")
    void testRapidSendReceiveCycling() throws Exception {
        // Buffer is sized to the message on purpose: receiveWithTimeout waits
        // for "buffer full OR deadline", so an oversized buffer here would make
        // each of the 100 iterations burn the full 1 s timeout (~100 s test).
        int iterations = 100;
        for (int i = 0; i < iterations; i++) {
            byte[] data = ("message-" + i).getBytes();
            transport.send(ByteBuffer.wrap(data));
            transport.onRead(channel, transport.getOutboundQueue());

            ByteBuffer received = ByteBuffer.allocate(data.length);
            int n = transport.receiveWithTimeout(received, 1, TimeUnit.SECONDS);
            assertThat(n).isEqualTo(data.length)
                .as("Iteration " + i + " failed");
            received.flip();
            assertThat(new String(received.array(), 0, n))
                .as("Iteration " + i + " data mismatch")
                .isEqualTo(new String(data));
        }
    }

    @Test
    @DisplayName("Empty send does not corrupt state")
    void testEmptySend() {
        transport.send(ByteBuffer.wrap(new byte[0]));
        transport.onRead(channel, transport.getOutboundQueue());

        ByteBuffer received = ByteBuffer.allocate(10);
        int n = transport.receiveWithTimeout(received, 100, TimeUnit.MILLISECONDS);
        assertThat(n).isLessThanOrEqualTo(0);
    }

    @Test
    @DisplayName("Close clears buffer")
    void testCloseClearsBuffer() {
        transport.send(ByteBuffer.wrap("data".getBytes()));
        transport.close();

        ByteBuffer received = ByteBuffer.allocate(10);
        int n = transport.receiveWithTimeout(received, 100, TimeUnit.MILLISECONDS);
        assertThat(n).isLessThanOrEqualTo(0);
    }

    /**
     * Simple test channel that stores data internally.
     *
     * <p>Append cursor + read cursor over a flat array: the previous
     * implementation called {@code flip()} on every read, which is not
     * idempotent — a partial read followed by a second read swapped
     * position/limit and corrupted the unread bytes.
     */
    private static class TestDataChannel implements DataChannel {
        private final byte[] internal = new byte[65536];
        private int size;
        private int readPos;
        private volatile boolean open = true;

        public void putData(byte[] data) {
            synchronized (internal) {
                System.arraycopy(data, 0, internal, size, data.length);
                size += data.length;
            }
        }

        @Override
        public int read(ByteBuffer dst) {
            synchronized (internal) {
                int toRead = Math.min(size - readPos, dst.remaining());
                if (toRead <= 0) {
                    return 0;
                }
                dst.put(internal, readPos, toRead);
                readPos += toRead;
                if (readPos == size) {
                    readPos = 0;
                    size = 0;
                }
                return toRead;
            }
        }

        @Override
        public int write(ByteBuffer src) {
            synchronized (internal) {
                int n = src.remaining();
                src.get(internal, size, n);
                size += n;
                return n;
            }
        }

        @Override
        public boolean isOpen() { return open; }

        @Override
        public void close() { open = false; }

        @Override
        public SelectionKey getSelectionKey() { return null; }
    }
}