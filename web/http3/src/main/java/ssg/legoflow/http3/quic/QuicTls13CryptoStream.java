package ssg.legoflow.http3.quic;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Reassembles the TLS handshake byte stream from QUIC CRYPTO frames
 * and yields complete handshake messages in order.
 *
 * <p>QUIC streams are byte streams: CRYPTO frames carry
 * {@code (offset, data)} and may arrive out of order (RFC 9000 §12).
 * This accumulator buffers out-of-order segments and drains them in
 * offset order, then frames the stream into handshake messages
 * (1-byte type + 3-byte length + body, RFC 8446 B.3). The handshake
 * messages of one connection always form a prefix of the stream, so
 * incomplete trailing bytes wait for more CRYPTO data.</p>
 *
 * @since 0.1.0
 */
public final class QuicTls13CryptoStream {

    /** The minimum handshake message header (type + uint24 length). */
    public static final int MESSAGE_HEADER_LENGTH = 4;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /** Segments not yet drainable (a gap precedes them). */
    private final TreeMap<Long, byte[]> pending = new TreeMap<>();

    private long nextOffset;

    /**
     * Appends one CRYPTO frame segment.
     *
     * @param offset the stream offset of the first byte
     * @param data   the segment bytes (may be empty)
     */
    public void feed(long offset, byte[] data) {
        if (data.length == 0) {
            return;
        }
        if (offset + data.length < nextOffset) {
            return; // fully retransmitted: ignore
        }
        if (offset > nextOffset) {
            pending.put(offset, data);
            drainPending();
            return;
        }
        // contiguous from nextOffset (possibly overlapping the tail)
        int skip = (int) (nextOffset - offset);
        int n = data.length - skip;
        out.write(data, skip, n);
        nextOffset += n;
        drainPending();
    }

    private void drainPending() {
        while (true) {
            var first = pending.firstEntry();
            if (first == null || first.getKey() > nextOffset) {
                return;
            }
            byte[] data = first.getValue();
            long key = first.getKey();
            pending.remove(key);
            if (key == nextOffset) {
                out.write(data, 0, data.length);
                nextOffset += data.length;
            } else if (key < nextOffset) {
                int skip = (int) (nextOffset - key);
                out.write(data, skip, data.length - skip);
                nextOffset += data.length - skip;
            }
        }
    }

    /**
     * The next stream offset (the count of bytes consumed in order).
     *
     * @return the offset
     */
    public long offset() {
        return nextOffset;
    }

    /**
     * Extracts every complete handshake message currently in the
     * stream, in order. Each returned array is the complete wire
     * message (type + uint24 length + body).
     *
     * @return the complete messages (may be empty)
     */
    public List<byte[]> nextMessages() {
        List<byte[]> messages = new ArrayList<>();
        byte[] buffer = out.toByteArray();
        int pos = 0;
        while (buffer.length - pos >= MESSAGE_HEADER_LENGTH) {
            int len = ((buffer[pos + 1] & 0xFF) << 16)
                    | ((buffer[pos + 2] & 0xFF) << 8)
                    | (buffer[pos + 3] & 0xFF);
            if (buffer.length - pos < MESSAGE_HEADER_LENGTH + len) {
                break; // the body is not fully present yet
            }
            byte[] message = new byte[MESSAGE_HEADER_LENGTH + len];
            System.arraycopy(buffer, pos, message, 0, message.length);
            messages.add(message);
            pos += message.length;
        }
        if (pos > 0) {
            // re-anchor the buffer at the undrained tail
            byte[] rest = new byte[buffer.length - pos];
            System.arraycopy(buffer, pos, rest, 0, rest.length);
            out.reset();
            out.write(rest, 0, rest.length);
        }
        return messages;
    }
}
