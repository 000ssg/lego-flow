package ssg.legoflow.media.rtp.codec;

import ssg.legoflow.media.rtp.packet.HeaderExtension;
import ssg.legoflow.media.rtp.packet.RtpHeader;
import ssg.legoflow.media.rtp.packet.RtpPacket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
/**
 * Codec for encoding and decoding RTP packets to/from {@link ByteBuffer} (RFC 3550 Section 5).
 *
 * <p>Handles the full RTP header with bit-level manipulation of the first byte
 * (version, padding, extension, CSRC count) and second byte (marker, payload type).
 *
 * <p>Encoding allocates a fresh buffer per call. The returned buffer is owned
 * by the caller until it has been sent; the earlier shared pool returned the
 * same buffer in a {@code finally} after handing it to the caller, so a
 * concurrent encoder could overwrite bytes the first caller was still sending
 * (data race on the send path) — and with no return API the pool never
 * recycled anyway.
 *
 * @since 0.1.0
 */
public final class RtpCodec {

    private RtpCodec() {}

    /**
     * Encodes an RTP packet into a newly allocated {@link ByteBuffer}.
     *
     * @param packet the RTP packet to encode
     * @return a ByteBuffer containing the encoded packet (position=0, limit=length)
     */
    public static ByteBuffer encode(RtpPacket packet) {
        var header = packet.header();
        byte[] payload = packet.payload();
        int size = header.totalSize() + payload.length;

        ByteBuffer buf = ByteBuffer.allocate(size);

        // Byte 0: V=2, P, X, CC
        int firstByte = (header.version() & 0x03) << 6;
        if (header.padding()) firstByte |= 0x20;
        if (header.extension()) firstByte |= 0x10;
        firstByte |= header.csrcCount() & 0x0F;
        buf.put((byte) firstByte);

        // Byte 1: M, PT
        int secondByte = header.payloadType() & 0x7F;
        if (header.marker()) secondByte |= 0x80;
        buf.put((byte) secondByte);

        // Bytes 2-3: sequence number
        buf.putShort((short) header.sequenceNumber());

        // Bytes 4-7: timestamp (32-bit unsigned)
        buf.putInt((int) header.timestamp());

        // Bytes 8-11: SSRC (32-bit unsigned)
        buf.putInt((int) header.ssrc());

        // CSRC list
        for (long csrc : header.csrcList()) {
            buf.putInt((int) csrc);
        }

        // Header extension
        if (header.headerExtension().isPresent()) {
            var ext = header.headerExtension().get();
            buf.putShort((short) ext.profile());
            buf.putShort((short) ext.lengthInWords());
            buf.put(ext.data());
        }

        // Payload
        buf.put(payload);

        buf.flip();
        return buf;
    }

    /**
     * Decodes an RTP packet from a {@link ByteBuffer}.
     *
     * <p>Reads from the current position. After decoding, the buffer position
     * is advanced past the decoded packet.
     *
     * @param buf the source buffer
     * @return the decoded RTP packet
     * @throws IllegalArgumentException if the buffer contains invalid data
     */
    public static RtpPacket decode(ByteBuffer buf) {
        if (buf.remaining() < RtpHeader.FIXED_SIZE) {
            throw new IllegalArgumentException(
                    "Buffer too small for RTP header: " + buf.remaining() + " bytes");
        }

        // Byte 0: V, P, X, CC
        int firstByte = buf.get() & 0xFF;
        int version = (firstByte >> 6) & 0x03;
        boolean padding = (firstByte & 0x20) != 0;
        boolean extensionBit = (firstByte & 0x10) != 0;
        int csrcCount = firstByte & 0x0F;

        // Byte 1: M, PT
        int secondByte = buf.get() & 0xFF;
        boolean marker = (secondByte & 0x80) != 0;
        int payloadType = secondByte & 0x7F;

        // Bytes 2-3: sequence number
        int sequenceNumber = buf.getShort() & 0xFFFF;

        // Bytes 4-7: timestamp
        long timestamp = buf.getInt() & 0xFFFFFFFFL;

        // Bytes 8-11: SSRC
        long ssrc = buf.getInt() & 0xFFFFFFFFL;

        // CSRC list
        List<Long> csrcList = new ArrayList<>(csrcCount);
        for (int i = 0; i < csrcCount; i++) {
            csrcList.add(buf.getInt() & 0xFFFFFFFFL);
        }

        // Header extension
        Optional<HeaderExtension> headerExtension;
        if (extensionBit) {
            int profile = buf.getShort() & 0xFFFF;
            int extLengthWords = buf.getShort() & 0xFFFF;
            byte[] extData = new byte[extLengthWords * 4];
            buf.get(extData);
            headerExtension = Optional.of(new HeaderExtension(profile, extData));
        } else {
            headerExtension = Optional.empty();
        }

        // Handle padding: the last byte of the padding indicates the padding length
        int payloadLength = buf.remaining();
        byte[] rawPayload = new byte[payloadLength];
        buf.get(rawPayload);

        byte[] payload;
        if (padding && payloadLength > 0) {
            int paddingLength = rawPayload[payloadLength - 1] & 0xFF;
            if (paddingLength > payloadLength || paddingLength == 0) {
                throw new IllegalArgumentException("Invalid padding length: " + paddingLength);
            }
            payload = new byte[payloadLength - paddingLength];
            System.arraycopy(rawPayload, 0, payload, 0, payload.length);
        } else {
            payload = rawPayload;
        }

        var header = new RtpHeader(version, padding, extensionBit, marker,
                payloadType, sequenceNumber, timestamp, ssrc,
                csrcList, headerExtension);
        return new RtpPacket(header, payload);
    }

    /**
     * Decodes an RTP packet from a byte array.
     *
     * @param data   the source byte array
     * @param offset the start offset
     * @param length the number of bytes to decode
     * @return the decoded RTP packet
     */
    public static RtpPacket decode(byte[] data, int offset, int length) {
        return decode(ByteBuffer.wrap(data, offset, length));
    }
}
