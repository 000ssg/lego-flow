package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the head-buffer in-memory transport (the kafka/nats/
 * xmpp base): the defining property is that a partially-read buffer is
 * held at the HEAD of the stream (not re-queued), so its remainder drains
 * before any later send — byte-stream order. Plus the close/EOF
 * signaling, the timeout-is-not-EOF contract, and the zero-length send
 * no-op (an empty buffer on the wire is indistinguishable from the
 * poison marker — the D-41 contract the sibling InMemoryByteTransport
 * got; this base had the same latent bug).
 */
class InMemoryByteHeadBufferTest {

    private static InMemoryByteHeadBuffer[] pair() {
        var q1 = new LinkedBlockingQueue<ByteBuffer>();
        var q2 = new LinkedBlockingQueue<ByteBuffer>();
        var a = new InMemoryByteHeadBuffer(q1, q2);
        var b = new InMemoryByteHeadBuffer(q2, q1);
        a.setPeer(b);
        b.setPeer(a);
        return new InMemoryByteHeadBuffer[]{a, b};
    }

    /** Reads exactly n bytes, looping over the transport's per-buffer short reads. */
    private static byte[] readN(InMemoryByteHeadBuffer t, int n) {
        var buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = t.receiveWithTimeout(ByteBuffer.wrap(buf, got, n - got), 5, TimeUnit.SECONDS);
            assertThat(r).as("read %d bytes (got %d so far)", n, got).isGreaterThan(0);
            got += r;
        }
        return buf;
    }

    @Test
    void roundTrip() {
        var pair = pair();
        byte[] data = {1, 2, 3, 4, 5};
        pair[0].send(ByteBuffer.wrap(data));
        assertThat(readN(pair[1], 5)).isEqualTo(data);
    }

    @Test
    void partialReadRemainderDrainsBeforeLaterSend() {
        var pair = pair();
        byte[] a = {1, 2, 3, 4};
        pair[0].send(ByteBuffer.wrap(a));
        // Read only the first two bytes — the {3,4} remainder is held at
        // the head of the stream, NOT re-queued behind later sends.
        assertThat(readN(pair[1], 2)).isEqualTo(new byte[]{1, 2});
        byte[] b = {9, 8};
        pair[0].send(ByteBuffer.wrap(b));
        // The next read must see the remainder of A before B's bytes.
        assertThat(readN(pair[1], 4)).isEqualTo(new byte[]{3, 4, 9, 8});
    }

    @Test
    void timeoutWhileOpenIsNotEof() {
        var pair = pair();
        int n = pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 100, TimeUnit.MILLISECONDS);
        assertThat(n).as("timeout returns -1").isEqualTo(-1);
        assertThat(pair[1].isOpen()).as("a timeout is never an EOF").isTrue();
        // The connection still works afterwards.
        pair[0].send(ByteBuffer.wrap(new byte[]{7}));
        assertThat(readN(pair[1], 1)).isEqualTo(new byte[]{7});
    }

    @Test
    void closeDeliversEofToPeer() {
        var pair = pair();
        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2}));
        pair[0].close();
        assertThat(readN(pair[1], 2)).isEqualTo(new byte[]{1, 2});
        // The pill follows the data: the next read is EOF, and further
        // reads stay EOF.
        int n = pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 500, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(-1);
        n = pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 500, TimeUnit.MILLISECONDS);
        assertThat(n).isEqualTo(-1);
    }

    @Test
    void closeWakesBlockedReader() throws Exception {
        var pair = pair();
        var reader = Thread.ofVirtual().start(() ->
                pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 30, TimeUnit.SECONDS));
        Thread.sleep(50); // let the reader park
        pair[0].close();
        reader.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(reader.isAlive()).as("the close woke the parked reader").isFalse();
    }

    @Test
    void interruptedReceiveReturnsMinusOne() throws Exception {
        var pair = pair();
        var holder = new int[1];
        var reader = Thread.ofVirtual().start(() ->
                holder[0] = pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 30, TimeUnit.SECONDS));
        Thread.sleep(50);
        reader.interrupt();
        reader.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(holder[0]).isEqualTo(-1);
    }

    @Test
    void closeIsIdempotent() {
        var pair = pair();
        pair[0].close();
        pair[0].close();
        assertThat(pair[0].isOpen()).isFalse();
        assertThat(pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 500, TimeUnit.MILLISECONDS))
                .isEqualTo(-1);
    }

    @Test
    void sendAfterCloseIsIgnored() {
        var pair = pair();
        pair[0].close();
        pair[0].send(ByteBuffer.wrap(new byte[]{5, 6})); // must not reach the peer
        assertThat(pair[1].receiveWithTimeout(ByteBuffer.wrap(new byte[8]), 500, TimeUnit.MILLISECONDS))
                .isEqualTo(-1);
    }

    @Test
    void sendCopiesTheBuffer() {
        var pair = pair();
        var original = ByteBuffer.wrap(new byte[]{1, 2, 3});
        pair[0].send(original);
        original.put(0, (byte) 0xFF); // mutate the caller's array after send
        assertThat(readN(pair[1], 3)).isEqualTo(new byte[]{1, 2, 3});
    }

    @Test
    void emptySendEnqueuesNothing() {
        var pair = pair();
        pair[0].send(ByteBuffer.allocate(0));
        // Without the guard the empty buffer IS the poison marker: the
        // peer would see a premature EOF while the connection is open.
        assertThat(pair[1].isOpen()).isTrue();
        pair[0].send(ByteBuffer.wrap(new byte[]{7}));
        assertThat(readN(pair[1], 1)).isEqualTo(new byte[]{7});
    }

    @Test
    void multipleBuffersDeliverInFifoOrder() {
        var pair = pair();
        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2}));
        pair[0].send(ByteBuffer.wrap(new byte[]{3, 4}));
        pair[0].send(ByteBuffer.wrap(new byte[]{5}));
        assertThat(readN(pair[1], 5)).isEqualTo(new byte[]{1, 2, 3, 4, 5});
    }
}
