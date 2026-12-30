package ssg.legoflow.http3.quic;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Represents a QUIC packet containing zero or more frames.
 *
 * <p>Connection IDs are variable-length byte sequences (0..20 bytes in
 * long-header packets, RFC 9000 §17.2). The {@code token} field carries the
 * address-validation token of an Initial packet (from a Retry packet or
 * NEW_TOKEN frame) or the retry token of a Retry packet;
 * {@code retryIntegrityTag} is the 16-byte Retry Integrity Tag of a Retry
 * packet (RFC 9000 §17.2.5, computed per RFC 9001 §5.8).
 * {@code supportedVersions} is the version list of a Version Negotiation
 * packet. Both {@code packetNumber} and {@code frames} are empty/zero for
 * Retry and Version Negotiation packets, which carry no packet number.</p>
 *
 * @param type              the packet type
 * @param destinationCid    the Destination Connection ID
 * @param sourceCid         the Source Connection ID
 * @param token             the Initial token or Retry token (empty when absent)
 * @param retryIntegrityTag the 16-byte Retry Integrity Tag (empty when not a Retry)
 * @param supportedVersions the supported version list of a Version Negotiation packet (empty otherwise)
 * @param packetNumber      the packet number (0 for Retry and Version Negotiation packets)
 * @param frames            the frames in this packet (empty for Retry and Version Negotiation packets)
 * @since 0.1.0
 */
public record QuicPacket(
        QuicPacketType type,
        byte[] destinationCid,
        byte[] sourceCid,
        byte[] token,
        byte[] retryIntegrityTag,
        List<Integer> supportedVersions,
        long packetNumber,
        List<QuicFrame> frames
) {

    /** Empty byte sequence — use for absent tokens/tags. */
    public static final byte[] EMPTY = new byte[0];

    /**
     * Creates a QuicPacket with defensive copies of all byte sequences
     * and the frame/version lists.
     *
     * @param type              the packet type
     * @param destinationCid    the Destination Connection ID
     * @param sourceCid         the Source Connection ID
     * @param token             the Initial token or Retry token
     * @param retryIntegrityTag the Retry Integrity Tag
     * @param supportedVersions the supported version list
     * @param packetNumber      the packet number
     * @param frames            the frames
     */
    public QuicPacket {
        destinationCid = Objects.requireNonNull(destinationCid, "destinationCid").clone();
        sourceCid = Objects.requireNonNull(sourceCid, "sourceCid").clone();
        token = Objects.requireNonNull(token, "token").clone();
        retryIntegrityTag = Objects.requireNonNull(retryIntegrityTag, "retryIntegrityTag").clone();
        supportedVersions = List.copyOf(supportedVersions);
        frames = List.copyOf(frames);
    }

    /**
     * Returns the QUIC version carried by this packet:
     * {@code 0x00000001} for all packet types, {@code 0} for Version
     * Negotiation packets (RFC 9000 §17.2.1).
     *
     * @return the version field value
     * @since 0.1.0
     */
    public int version() {
        return type == QuicPacketType.VERSION_NEGOTIATION ? 0 : QuicPacketCodec.QUIC_VERSION_1;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof QuicPacket other)) {
            return false;
        }
        return packetNumber == other.packetNumber
                && type == other.type
                && Arrays.equals(destinationCid, other.destinationCid)
                && Arrays.equals(sourceCid, other.sourceCid)
                && Arrays.equals(token, other.token)
                && Arrays.equals(retryIntegrityTag, other.retryIntegrityTag)
                && supportedVersions.equals(other.supportedVersions)
                && frames.equals(other.frames);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type,
                Arrays.hashCode(destinationCid),
                Arrays.hashCode(sourceCid),
                Arrays.hashCode(token),
                Arrays.hashCode(retryIntegrityTag),
                supportedVersions,
                packetNumber,
                frames);
    }

    @Override
    public String toString() {
        return "QuicPacket[" + type + " pn=" + packetNumber
                + " dcid=" + (destinationCid.length + "B")
                + " scid=" + (sourceCid.length + "B")
                + " frames=" + frames.size() + "]";
    }
}
