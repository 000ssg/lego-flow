package ssg.legoflow.service.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.util.ArrayDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ByteTransport} implementation backed by a {@link DataChannel} in the service pipeline.
 *
 * <p>This is the production transport. It owns <b>no sockets</b>: the channel is created,
 * registered, and driven by the {@code SelectableChannelManager} selector thread, and this
 * class only moves bytes between that channel and the protocol core.
 *
 * <p>Ring buffer: one writer ({@link #onRead}), one reader ({@link #receiveWithTimeout}).
 * <p>Outbound queue: {@link #send} enqueues and wakes the selector for OP_WRITE; the actual
 * write happens in {@link #onWrite} — never write the channel from the calling thread.
 *
 * <p><b>Single-writer discipline:</b> the manager may dispatch concurrent {@code fireWrite}
 * events (one task per writable event), so {@link #onWrite} drains under a lock and a
 * partially written buffer is re-inserted at the <b>head</b> of the queue. Both guarantees
 * keep the on-the-wire byte stream exactly FIFO even when drains overlap and the socket
 * accepts only part of a buffer.
 *
 * <p>One instance per connection.
 *
 * @since 0.2.0
 */
public class PipelineByteTransport implements ByteTransport {

    private static final Logger LOG = LoggerFactory.getLogger(PipelineByteTransport.class);
    private static final int BUFFER_SIZE = 65536;

    private final DataChannel channel;

    // Ring buffer state
    private final byte[] buffer = new byte[BUFFER_SIZE];
    private int start;
    private int end;
    private volatile int count;
    /** Protected so subclasses can override receiveWithTimeout with their own semantics. */
    protected final Semaphore available = new Semaphore(0);

    // Outbound queue — guarded by writeLock; head-ordered FIFO.
    private final Object writeLock = new Object();
    private final ArrayDeque<ByteBuffer> outboundQueue = new ArrayDeque<>();
    private final AtomicBoolean open = new AtomicBoolean(true);

    public PipelineByteTransport(DataChannel channel) {
        this.channel = channel;
    }

    /** Called by the pipeline when data arrives from the channel. */
    public void onRead(DataChannel ch, ByteBuffer data) {
        if (!open.get()) return;
        int n = data == null ? 0 : data.remaining();
        add(data);
        if (n > 0) available.release(1);
    }

    public synchronized int add(ByteBuffer src) {
        int n = src.remaining();
        if (n == 0) return 0;

        if (count + n > buffer.length) {
            if (count > 0) {
                // Compact: move all data to the beginning of the buffer
                // Handle both contiguous and wrapped cases correctly
                if (start <= end) {
                    // Contiguous: data is in [start, end)
                    System.arraycopy(buffer, start, buffer, 0, count);
                } else {
                    // Wrapped: data is in [start, buffer.length) and [0, end)
                    int firstPart = buffer.length - start;
                    int secondPart = end;
                    // Copy first part
                    System.arraycopy(buffer, start, buffer, 0, firstPart);
                    // Copy second part
                    System.arraycopy(buffer, 0, buffer, firstPart, secondPart);
                }
                end = count;
                start = 0;
            }
            if (count + n > buffer.length) {
                LOG.warn("Buffer overflow: {} + {} > {} — dropping {} bytes",
                        count, n, buffer.length, n);
                return 0;
            }
        }

        int first = Math.min(n, buffer.length - end);
        src.get(buffer, end, first);
        end = (end + first) % buffer.length;
        if (first < n) {
            src.get(buffer, 0, n - first);
            end = n - first;
        }
        count += n;
        return n;
    }

    public synchronized int fetch(ByteBuffer dst) {
        if (count == 0) return 0;
        int n = Math.min(count, dst.remaining());

        int first = Math.min(n, buffer.length - start);
        dst.put(buffer, start, first);
        if (first < n) {
            dst.put(buffer, 0, n - first);
        }
        start = (start + n) % buffer.length;
        count -= n;
        return n;
    }

    public int peek() {
        return count;
    }

    /** Called by the pipeline when the channel is writable. */
    public void onWrite(DataChannel ch) {
        synchronized (writeLock) {
            if (!open.get()) return;
            ByteBuffer buf = outboundQueue.pollFirst();
            while (buf != null) {
                if (buf.hasRemaining()) {
                    try {
                        channel.write(buf);
                    } catch (IOException e) {
                        LOG.warn("Outbound flush failed", e);
                        close();
                        return;
                    }
                    if (buf.hasRemaining()) {
                        // Partial write — the socket accepted only part of the buffer.
                        // Re-insert at the HEAD so the next drain continues this buffer
                        // before anything queued behind it (FIFO byte order on the wire).
                        outboundQueue.addFirst(buf);
                        break;
                    }
                }
                buf = outboundQueue.pollFirst();
            }
            registerOps();
        }
    }

    private void registerOps() {
        var key = channel.getSelectionKey();
        if (key == null) return;
        try {
            int ops = SelectionKey.OP_READ;
            boolean hasPending;
            synchronized (writeLock) {
                hasPending = !outboundQueue.isEmpty();
            }
            if (hasPending) ops |= SelectionKey.OP_WRITE;
            key.interestOps(ops);
        } catch (Exception e) {
            LOG.debug("Failed to update interest ops", e);
        }
    }

    @Override
    public void send(ByteBuffer data) {
        if (!open.get()) return;
        // Consume bytes from the caller's buffer: advance position to limit.
        // We duplicate to preserve the caller's position/limit for the queue,
        // then advance the caller's position so repeated sends drain the buffer.
        int pos = data.position();
        int lim = data.limit();
        var dup = data.duplicate();
        dup.position(pos);
        dup.limit(lim);
        synchronized (writeLock) {
            outboundQueue.addLast(dup);
        }
        data.position(lim);
        registerOps();
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        if (!open.get()) return -1;

        long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
        int fetched = 0;

        while (buffer.hasRemaining()) {
            long remainingMs = deadline - System.currentTimeMillis();
            if (remainingMs <= 0) return fetched > 0 ? fetched : -1;

            // Fast path: data already in buffer
            if (peek() >= buffer.remaining()) {
                int n = fetch(buffer);
                fetched += n;
                if (n == 0) break;
                continue;
            }

            // Wait for more data
            try {
                if (!available.tryAcquire(1, remainingMs, TimeUnit.MILLISECONDS)) {
                    return fetched > 0 ? fetched : -1;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return fetched > 0 ? fetched : -1;
            }

            // Data arrived — fetch it
            int n = fetch(buffer);
            fetched += n;
            if (n == 0) continue; // semaphore false positive — retry
        }

        return fetched;
    }

    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) return;
        synchronized (writeLock) {
            outboundQueue.clear();
        }
        try {
            channel.close();
        } catch (IOException e) {
            LOG.debug("Error closing channel", e);
        }
    }

    @Override
    public boolean isOpen() {
        return open.get() && channel.isOpen();
    }

    public DataChannel getChannel() {
        return channel;
    }

    /**
     * Returns the number of buffers currently queued for outbound write.
     * Used by tests to verify enqueue-only behavior and by integration tests
     * to poll until the transport has drained its queue.
     */
    public int getOutboundQueueSize() {
        synchronized (writeLock) {
            return outboundQueue.size();
        }
    }

    /** Exposed for testing — dequeues the first buffer from the outbound queue. */
    public ByteBuffer getOutboundQueue() {
        synchronized (writeLock) {
            return outboundQueue.pollFirst();
        }
    }
}
