package ssg.legoflow.network.modbus.protocol;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Stream reassembly for Modbus TCP frames (enforce_dpdf Phase 7).
 *
 * <p>Feeds inbound read chunks and emits every complete frame — the same
 * accumulator pattern the service module's pipeline codecs use
 * ({@code LdapCodec.decodeStream}, {@code Http2FrameCodec}): MBAP framing
 * is header-driven (7-byte header, the length field covers unit + PDU),
 * so a read may carry zero, one, or several frames, and a frame may be
 * split across reads.
 *
 * <p>Validation matches {@link ModbusCodec#read} — a malformed frame
 * (bad protocol ID, non-positive PDU length) raises
 * {@link ModbusException} and the accumulator is cleared; the service
 * handler treats that as a peer disconnect, exactly the socket branch's
 * decode-error-ends-connection behavior.
 *
 * <p>Not thread-safe — one instance per connection, owned by the client's
 * pipeline.
 *
 * @since 0.3.0
 */
public final class ModbusFrameAccumulator {

    private byte[] buffer = new byte[0];

    /**
     * Appends a read chunk and returns every complete frame it yields.
     * An empty list means more data is needed (the partial frame stays
     * buffered).
     *
     * @param data the fresh chunk (consumed)
     * @return the complete frames, in order
     * @throws ModbusException on a malformed frame (buffer cleared)
     */
    public List<ModbusFrame> feed(ByteBuffer data) {
        var frames = new ArrayList<ModbusFrame>();
        if (data == null || !data.hasRemaining()) {
            return frames;
        }
        int n = data.remaining();
        byte[] combined = Arrays.copyOf(buffer, buffer.length + n);
        data.get(combined, buffer.length, n);
        buffer = combined;

        int offset = 0;
        while (buffer.length - offset >= MbapHeader.HEADER_SIZE) {
            byte[] headerBytes = Arrays.copyOfRange(buffer, offset, offset + MbapHeader.HEADER_SIZE);
            MbapHeader header;
            try {
                header = MbapHeader.decode(headerBytes);
            } catch (ModbusException e) {
                buffer = new byte[0];
                throw e;
            }
            int total = MbapHeader.HEADER_SIZE - 1 + header.length(); // 6 + (unit + PDU)
            if (buffer.length - offset < total) {
                break; // partial frame — wait for more data
            }
            int pduLength = header.length() - 1;
            if (pduLength <= 0) {
                buffer = new byte[0];
                throw new ModbusException("Invalid PDU length: " + pduLength);
            }
            byte[] pdu = Arrays.copyOfRange(buffer, offset + 7, offset + total);
            frames.add(new ModbusFrame(header, pdu));
            offset += total;
        }
        buffer = Arrays.copyOfRange(buffer, offset, buffer.length);
        return frames;
    }

    /** The number of buffered (not yet completed) bytes. */
    public int bufferedBytes() {
        return buffer.length;
    }
}
