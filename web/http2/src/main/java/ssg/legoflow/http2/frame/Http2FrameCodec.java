package ssg.legoflow.http2.frame;

import ssg.legoflow.blocks.AbstractDataFilter;
import ssg.legoflow.blocks.Context;
import java.nio.ByteBuffer;
import ssg.legoflow.service.util.BufferPool;
import java.util.ArrayList;
import java.util.List;
public class Http2FrameCodec extends AbstractDataFilter<ByteBuffer> {

    private final Mode mode;
    private ByteBuffer accumulator;

    public enum Mode { ENCODE, DECODE }

    public Http2FrameCodec(Mode mode) {
        super(ByteBuffer.class);
        this.mode = mode;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected ByteBuffer[] doFilter(Context ctx, ByteBuffer... data) {
        return switch (mode) {
            case ENCODE -> encodeFrames(data);
            case DECODE -> decodeFrames(data);
        };
    }

    private ByteBuffer[] encodeFrames(ByteBuffer[] data) {
        var results = new ByteBuffer[data.length];
        for (int i = 0; i < data.length; i++) {
            var frame = Http2Frame.decode(data[i]);
            results[i] = frame.encode();
        }
        return results;
    }

    private ByteBuffer[] decodeFrames(ByteBuffer[] data) {
        var combined = combineWithAccumulator(data);
        var frames = new ArrayList<ByteBuffer>();
        splitFrames(combined, frames);
        storeRemainder(combined);
        return frames.toArray(new ByteBuffer[0]);
    }

    private ByteBuffer combineWithAccumulator(ByteBuffer[] data) {
        int totalSize = (accumulator != null ? accumulator.remaining() : 0);
        for (var buf : data) {
            totalSize += buf.remaining();
        }
        var combined = BufferPool.getBuffer(totalSize);
        if (accumulator != null) {
            combined.put(accumulator.duplicate());
            accumulator = null;
        }
        for (var buf : data) {
            combined.put(buf.duplicate());
        }
        combined.flip();
        return combined;
    }

    public boolean hasBufferedData() {
        return accumulator != null && accumulator.hasRemaining();
    }

    /**
     * Streaming decode: feed an input buffer (position → limit) into the
     * internal accumulator and return every COMPLETE frame. TCP delivers
     * arbitrary chunks, never frame-aligned units — an incomplete tail
     * stays buffered until the next feed. The service-branch channel
     * handlers (server loop / client response read) drive this from each
     * {@code onRead} delivery.
     *
     * @param data the bytes to feed (position → limit)
     * @return all complete frames in the accumulated input (may be empty)
     * @since 0.3.0
     */
    public List<Http2Frame> decode(ByteBuffer data) {
        var raw = new ArrayList<ByteBuffer>();
        var combined = combineWithAccumulator(new ByteBuffer[]{data});
        splitFrames(combined, raw);
        storeRemainder(combined);
        return raw.stream().map(Http2Frame::decode).toList();
    }

    /**
     * Splits all complete frames (9-byte header + payload) out of
     * {@code combined} (position → limit) into {@code out} as raw frame
     * buffers; the caller stores the tail via {@link #storeRemainder}.
     */
    private void splitFrames(ByteBuffer combined, List<ByteBuffer> out) {
        while (combined.remaining() >= Http2Frame.HEADER_SIZE) {
            combined.mark();
            int length = ((combined.get() & 0xFF) << 16)
                       | ((combined.get() & 0xFF) << 8)
                       | (combined.get() & 0xFF);
            combined.reset();

            int totalFrameSize = Http2Frame.HEADER_SIZE + length;
            if (combined.remaining() < totalFrameSize) {
                break;
            }

            var frameBytes = BufferPool.getBuffer(totalFrameSize);
            for (int i = 0; i < totalFrameSize; i++) {
                frameBytes.put(combined.get());
            }
            frameBytes.flip();
            out.add(frameBytes);
        }
    }

    /** Moves any partial-frame tail back into the accumulator. */
    private void storeRemainder(ByteBuffer combined) {
        if (combined.hasRemaining()) {
            accumulator = BufferPool.getBuffer(combined.remaining());
            accumulator.put(combined);
            accumulator.flip();
        } else {
            accumulator = null;
        }
    }

    public Http2Frame decodeFrame(ByteBuffer data) {
        return Http2Frame.decode(data);
    }

    public ByteBuffer encodeFrame(Http2Frame frame) {
        return frame.encode();
    }
}
