package ssg.legoflow.http3.quic;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Reassembles the TLS handshake byte stream from QUIC CRYPTO frames
 * and yields complete handshake messages in order.
 *
 * <p><b>Per-encryption-level flows</b> (RFC 9001 §4): CRYPTO data is
 * sequenced per encryption level — "If the packet uses the current TLS
 * receiving encryption level, sequence the data into the input flow as
 * usual ... If the packet is from a new encryption level, it is saved
 * for later processing by TLS. Once TLS moves to receiving from this
 * encryption level, saved data can be provided to TLS." Each flow has
 * its OWN offsets: the server's post-ServerHello flight
 * (EE‖Certificate‖CertificateVerify‖Finished) rides the HANDSHAKE flow
 * at offset 0, NOT after the ServerHello in one global stream (aioquic's
 * server emits exactly this — CRYPTO offset 0, length 593, in the
 * coalesced Handshake packet; the C6a interop stall was lego grafting
 * it onto a single global stream at offset len(ServerHello) and
 * corrupting the message sequence). Flows are consumed in order
 * (Initial, Handshake, 1-RTT) — the TLS message order — and a flow with
 * an incomplete trailing message blocks the flows after it.
 *
 * <p>Within a flow, CRYPTO frames carry {@code (offset, data)} and may
 * arrive out of order (RFC 9000 §12); the flow buffers out-of-order
 * segments and drains them in offset order, then frames the stream into
 * handshake messages (1-byte type + 3-byte length + body, RFC 8446 B.3).
 *
 * @since 0.1.0
 */
public final class QuicTls13CryptoStream {

    /** The minimum handshake message header (type + uint24 length). */
    public static final int MESSAGE_HEADER_LENGTH = 4;

    /** CRYPTO flows in consumption order — the {@code SecurityPhase} ordinals. */
    private static final int FLOW_COUNT = 3;

    private final Flow[] flows = new Flow[FLOW_COUNT];

    {
        for (int i = 0; i < FLOW_COUNT; i++) {
            flows[i] = new Flow();
        }
    }

    /** One CRYPTO flow (per encryption level): reassembly + framing. */
    private static final class Flow {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        /** Segments not yet drainable (a gap precedes them). */
        final TreeMap<Long, byte[]> pending = new TreeMap<>();

        long nextOffset;
        boolean fed;
    }

    /**
     * Appends one CRYPTO frame segment to the flow of the given
     * encryption level.
     *
     * @param flow   the encryption level (the {@code SecurityPhase} ordinal)
     * @param offset the flow offset of the first byte
     * @param data   the segment bytes (may be empty)
     */
    public void feed(int flow, long offset, byte[] data) {
        if (data.length == 0) {
            return;
        }
        Flow f = flows[flow];
        f.fed = true;
        if (offset + data.length < f.nextOffset) {
            return; // fully retransmitted: ignore
        }
        if (offset > f.nextOffset) {
            f.pending.put(offset, data);
            drainPending(f);
            return;
        }
        // contiguous from nextOffset (possibly overlapping the tail)
        int skip = (int) (f.nextOffset - offset);
        int n = data.length - skip;
        f.out.write(data, skip, n);
        f.nextOffset += n;
        drainPending(f);
    }

    private void drainPending(Flow f) {
        while (true) {
            var first = f.pending.firstEntry();
            if (first == null || first.getKey() > f.nextOffset) {
                return;
            }
            byte[] data = first.getValue();
            long key = first.getKey();
            f.pending.remove(key);
            if (key == f.nextOffset) {
                f.out.write(data, 0, data.length);
                f.nextOffset += data.length;
            } else if (key < f.nextOffset) {
                int skip = (int) (f.nextOffset - key);
                f.out.write(data, skip, data.length - skip);
                f.nextOffset += data.length - skip;
            }
        }
    }

    /**
     * The next offset of one flow (the count of bytes consumed in
     * order in that flow).
     *
     * @param flow the encryption level (the {@code SecurityPhase} ordinal)
     * @return the offset
     */
    public long offset(int flow) {
        return flows[flow].nextOffset;
    }

    /**
     * Extracts every complete handshake message currently in the
     * flows, in flow order (Initial, Handshake, 1-RTT). Each returned
     * array is the complete wire message (type + uint24 length +
     * body). A flow whose buffered bytes end in an incomplete message
     * blocks the deeper flows — the state machine consumes messages
     * in order, and the deeper flow's bytes are only meaningful after
     * this one's messages (RFC 9001 §4 "saved for later processing").
     *
     * @return the complete messages (may be empty)
     */
    public List<byte[]> nextMessages() {
        List<byte[]> messages = new ArrayList<>();
        for (Flow f : flows) {
            if (!f.fed) {
                continue; // nothing received at this level yet
            }
            byte[] buffer = f.out.toByteArray();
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
                f.out.reset();
                f.out.write(rest, 0, rest.length);
            }
            if (buffer.length - pos > 0) {
                return messages; // incomplete tail: the deeper flows wait
            }
        }
        return messages;
    }
}
