package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the generic pipeline transport over a scripted
 * {@link DataChannel}: send-through, the background reader that a zero
 * read starts (and which closes the transport on channel EOF), the
 * error paths (read/write IOException close the transport instead of
 * hiding), and the open/close state machine.
 */
class PipelineTransportTest {

    /** Scripted channel: queued bytes for read, recorded bytes for write, injectable errors. */
    static final class FakeChannel implements DataChannel {
        final BlockingQueue<byte[]> inbound = new LinkedBlockingQueue<>();
        final BlockingQueue<byte[]> written = new LinkedBlockingQueue<>();
        final AtomicBoolean open = new AtomicBoolean(true);
        volatile boolean eof;
        volatile IOException readError;
        volatile IOException writeError;

        @Override
        public int read(ByteBuffer buffer) throws IOException {
            if (readError != null) throw readError;
            if (!open.get()) throw new IOException("channel closed");
            if (eof) return -1;
            byte[] data = inbound.poll();
            if (data == null) return 0;
            int n = Math.min(data.length, buffer.remaining());
            buffer.put(data, 0, n);
            return n;
        }

        @Override
        public int write(ByteBuffer buffer) throws IOException {
            if (writeError != null) throw writeError;
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            written.add(data);
            return data.length;
        }

        @Override
        public boolean isOpen() {
            return open.get();
        }

        @Override
        public SelectionKey getSelectionKey() {
            return null;
        }

        @Override
        public void close() throws IOException {
            open.set(false);
        }

        byte[] pollWritten() {
            return written.poll();
        }
    }

    private static void awaitClose(PipelineTransport t) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (t.isOpen() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    @Test
    void sendWritesThroughToChannel() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        transport.send(ByteBuffer.wrap(new byte[]{1, 2, 3}));
        assertThat(channel.pollWritten()).isEqualTo(new byte[]{1, 2, 3});
        transport.close();
    }

    @Test
    void sendAfterWriteIOExceptionClosesTransport() throws Exception {
        var channel = new FakeChannel();
        channel.writeError = new IOException("write failed");
        var transport = new PipelineTransport(channel);
        transport.send(ByteBuffer.wrap(new byte[]{1})); // logs + closes — must not throw
        assertThat(transport.isOpen()).isFalse();
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    void sendIsIgnoredWhenClosed() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        transport.close();
        transport.send(ByteBuffer.wrap(new byte[]{1}));
        assertThat(channel.written).isEmpty();
    }

    @Test
    void receiveReturnsAvailableData() throws Exception {
        var channel = new FakeChannel();
        channel.inbound.add(new byte[]{9, 8, 7});
        var transport = new PipelineTransport(channel);
        var buf = new byte[8];
        int n = transport.receiveWithTimeout(ByteBuffer.wrap(buf), 1, TimeUnit.SECONDS);
        assertThat(n).isEqualTo(3);
        assertThat(java.util.Arrays.copyOfRange(buf, 0, 3)).isEqualTo(new byte[]{9, 8, 7});
        transport.close();
    }

    @Test
    void zeroReadStartsBackgroundReaderWhichClosesOnChannelEof() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        int n = transport.receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 1, TimeUnit.SECONDS);
        assertThat(n).as("no data yet: 0, background reader starts").isZero();
        assertThat(transport.isOpen()).isTrue();

        channel.eof = true; // the background reader's next read returns -1
        awaitClose(transport);
        assertThat(transport.isOpen()).as("EOF on the channel closes the transport").isFalse();
    }

    @Test
    void receiveAfterCloseReturnsMinusOne() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        transport.close();
        assertThat(transport.receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 100, TimeUnit.MILLISECONDS))
                .isEqualTo(-1);
    }

    @Test
    void readIOExceptionClosesAndReturnsMinusOne() throws Exception {
        var channel = new FakeChannel();
        channel.readError = new IOException("read failed");
        var transport = new PipelineTransport(channel);
        assertThat(transport.receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 1, TimeUnit.MILLISECONDS))
                .isEqualTo(-1);
        assertThat(transport.isOpen()).isFalse();
    }

    @Test
    void closeClosesChannelAndIsIdempotent() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        transport.close();
        transport.close();
        assertThat(channel.isOpen()).isFalse();
        assertThat(transport.isOpen()).isFalse();
    }

    @Test
    void isOpenReflectsChannelState() throws Exception {
        var channel = new FakeChannel();
        var transport = new PipelineTransport(channel);
        assertThat(transport.isOpen()).isTrue();
        channel.close(); // the channel died under the transport
        assertThat(transport.isOpen()).as("a dead channel is not open").isFalse();
    }

    @Test
    void getChannelReturnsTheChannel() {
        var channel = new FakeChannel();
        assertThat(new PipelineTransport(channel).getChannel()).isSameAs(channel);
    }
}
