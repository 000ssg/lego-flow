package ssg.legoflow.messaging.stomp.adapter.websocket;

import ssg.legoflow.http.websocket.WebSocketFrame;
import ssg.legoflow.http.websocket.WebSocketSession;
import ssg.legoflow.messaging.stomp.core.StompCodec;
import ssg.legoflow.messaging.stomp.core.StompFrame;
import ssg.legoflow.service.channel.ByteTransport;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * STOMP transport over WebSocket text frames.
 *
 * <p>Implements byte-level {@link ByteTransport} backed by WebSocket text frames.
 * Each WebSocket text frame carries raw STOMP frame bytes. The caller (broker/client)
 * uses {@link ssg.legoflow.messaging.stomp.transport.StompFrameCodec} on top for
 * frame-level operations.
 *
 * <p>WebSocket provides message boundaries, so the NULL terminator is optional.
 * Use {@link StompFrameCodec} with {@code strictNull=false} when using this transport.
 */
public class WebSocketStompTransport implements ByteTransport {

    private final WebSocketSession session;
    private final BlockingQueue<ByteBuffer> incomingQueue = new LinkedBlockingQueue<>();
    private final AtomicBoolean open = new AtomicBoolean(true);
    private volatile Consumer<WebSocketFrame> frameSink;
    /** Tail of a chunk that did not fit the caller's buffer (short read). */
    private volatile ByteBuffer pending;

    /**
     * Creates a new STOMP transport adapter for the given WebSocket session.
     *
     * @param session the WebSocket session
     */
    public WebSocketStompTransport(WebSocketSession session) {
        this.session = session;
        session.onMessage(frame -> {
            if (open.get()) {
                String text = frame.getPayloadText();
                ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                incomingQueue.offer(buf);
            }
        });
        session.onClose(frame -> {
            if (open.compareAndSet(true, false)) {
                // Remote close: wake a parked reader with the close sentinel.
                incomingQueue.offer(ByteBuffer.allocate(0));
            }
        });
    }

    /**
     * Registers a consumer that receives outgoing WebSocket frames.
     *
     * @param sink the frame consumer
     */
    public void onFrame(Consumer<WebSocketFrame> sink) {
        this.frameSink = sink;
    }

    /**
     * Sends raw bytes through this transport. The bytes are sent as a single
     * WebSocket text frame.
     */
    @Override
    public void send(ByteBuffer data) {
        if (!open.get()) throw new IllegalStateException("Transport is closed");
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        var wsFrame = WebSocketFrame.text(text);
        var sink = this.frameSink;
        if (sink != null) {
            sink.accept(wsFrame);
        }
    }

    /**
     * Injects a WebSocket frame as if it was received from the network.
     *
     * @param frame the frame to inject
     */
    public void injectFrame(WebSocketFrame frame) {
        session.handleFrame(frame);
    }

    @Override
    public int receive(ByteBuffer buffer) {
        return receiveWithTimeout(buffer, Long.MAX_VALUE, TimeUnit.MILLISECONDS);
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        try {
            // A pending tail (short read) is served before the queue, so it
            // does not wait out the timeout. A stashed tail is positioned at
            // its head, so re-slice it to a buffer at position 0; a fresh
            // queue chunk is already wrapped at position 0 / limit N.
            ByteBuffer data = pending;
            pending = null;
            if (data != null) {
                data = data.slice();
            } else {
                data = incomingQueue.poll(timeout, unit);
            }
            if (data == null) return -1; // timed out (a close would have woken us)
            if (!data.hasRemaining()) {
                // Close sentinel: buffered data is drained first (it was
                // ahead in the queue), then EOF — mirrors the in-memory
                // pair's data-then-EOF contract.
                open.set(false);
                return -1;
            }
            int count = Math.min(buffer.remaining(), data.remaining());
            if (count == data.remaining()) {
                buffer.put(data);
            } else {
                // Short read: keep the tail for the next read so the
                // chunk's bytes are delivered in order (short reads are
                // the norm per the ByteTransport contract). data is at
                // position 0, so the slice spans the whole chunk.
                var tail = data.slice(); // the whole chunk, at position 0
                data.limit(count);       // the part delivered this read
                buffer.put(data);
                tail.position(count);    // skip the delivered prefix
                pending = tail;
            }
            return count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    @Override
    public void close() {
        if (open.compareAndSet(true, false)) {
            // Wake a reader parked in poll() so it observes EOF (-1)
            // instead of blocking forever on a closed transport.
            incomingQueue.offer(ByteBuffer.allocate(0));
            session.close();
        }
    }

    @Override
    public boolean isOpen() {
        return open.get() && session.isOpen();
    }

    /**
     * Returns the underlying WebSocket session.
     *
     * @return the session
     */
    public WebSocketSession getSession() {
        return session;
    }
}
