package ssg.legoflow.http3.quic;

import java.util.Arrays;

/**
 * QUIC packet protection glue (RFC 9001 §5): composes
 * {@link QuicAead} (payload), {@link QuicHeaderProtection} (header
 * mask), and {@link QuicKeySchedule} (keys) into the full
 * protect/unprotect of a QUIC packet, plus the Retry integrity tag
 * (RFC 9001 §5.8).
 *
 * <p>The sample is the 16 bytes of the protected packet starting
 * {@code pnOffset + 4} bytes in (RFC 9001 §5.5: "the 16 bytes of
 * ciphertext starting 4 bytes after the start of the packet number" —
 * packet coordinates; for a long header whose packet number is the last
 * {@code pnLen ≤ 4} header bytes this is ciphertext bytes
 * {@code [pnOffset + 4 − headerLen, ...)). The payload AAD is the
 * UNPROTECTED header, so unprotection first recovers the unprotected
 * header (the mask XOR is an involution) and only then decrypts.
 *
 * <p>Pinned by the RFC 9001 Appendix A.2 (1200-byte client Initial),
 * A.3 (135-byte server Initial), A.4 (Retry integrity), and A.5
 * (21-byte ChaCha20-Poly1305 short-header packet) golden packets.
 */
public final class QuicPacketProtection {

    /**
     * The result of unprotecting a packet.
     *
     * @param wirePacketNumber the packet number as written in the header (the
     *                         truncated form — {@code fullPn mod 2^(8·pnLen)})
     * @param payload          the decrypted packet payload
     */
    public record Decrypted(long wirePacketNumber, byte[] payload) {
    }

    private QuicPacketProtection() {
    }

    /**
     * Protects a packet: encrypts the payload with the AEAD (nonce =
     * iv XOR the FULL packet number, AAD = the unprotected header),
     * derives the header-protection mask from the ciphertext sample,
     * and applies it to the header.
     *
     * <p>The header itself carries only the TRUNCATED packet number
     * (its low {@code 8·pnLen} bits, written by the caller); the
     * {@code packetNumber} argument is the full value used for the
     * nonce (RFC 9001 §5.3) — the two differ once the packet number
     * exceeds the wire encoding (as in the RFC 9001 A.5 vector, where
     * 654360564 is transmitted in 3 bytes).
     *
     * @param unprotectedHeader the header as it is to be sent, unmasked,
     *                          with the truncated packet number in place
     * @param pnOffset          packet-number byte offset within the header
     * @param pnLen             packet-number length in bytes (2-4 long, 1-4 short)
     * @param longHeader        true for long headers (4-bit byte-0 mask), false for short (5-bit)
     * @param packetNumber      the full packet number (nonce derivation)
     * @param payload           the packet payload (frames)
     * @return the full protected packet: protected header ‖ ciphertext ‖ tag
     */
    public static byte[] protect(QuicAead.Algorithm aead, QuicKeySchedule.QuicTlsKeys keys,
                                 byte[] unprotectedHeader, int pnOffset, int pnLen,
                                 boolean longHeader, long packetNumber, byte[] payload) {
        byte[] ctTag = QuicAead.encrypt(aead, keys.key(),
                QuicHeaderProtection.nonce(keys.iv(), packetNumber), unprotectedHeader, payload);
        byte[] packet = new byte[unprotectedHeader.length + ctTag.length];
        System.arraycopy(unprotectedHeader, 0, packet, 0, unprotectedHeader.length);
        System.arraycopy(ctTag, 0, packet, unprotectedHeader.length, ctTag.length);
        byte[] mask = sampleMask(aead, keys, packet, pnOffset);
        QuicHeaderProtection.applyMask(packet, pnOffset, pnLen, longHeader, mask);
        return packet;
    }

    /**
     * Unprotects a packet: recovers the unprotected header from the
     * mask (the AAD), and decrypts the payload (verifying the tag)
     * with the nonce derived from the reconstructed FULL packet
     * number (RFC 9001 §5.3) — the header itself carries only the
     * truncated form.
     *
     * @param packet         the full protected packet
     * @param headerLen      the header length in bytes
     * @param pnOffset       packet-number byte offset within the header
     * @param pnLen          packet-number length in bytes
     * @param longHeader     true for long headers (4-bit byte-0 mask), false for short (5-bit)
     * @param packetNumber   the reconstructed full packet number (nonce derivation)
     * @return the wire (truncated) packet number read from the header
     *         and the decrypted payload
     */
    public static Decrypted unprotect(QuicAead.Algorithm aead, QuicKeySchedule.QuicTlsKeys keys,
                                      byte[] packet, int headerLen, int pnOffset, int pnLen,
                                      boolean longHeader, long packetNumber) {
        byte[] mask = sampleMask(aead, keys, packet, pnOffset);
        byte[] unprotectedHeader = Arrays.copyOfRange(packet, 0, headerLen);
        QuicHeaderProtection.applyMask(unprotectedHeader, pnOffset, pnLen, longHeader, mask);
        long wirePn = QuicHeaderProtection.readPacketNumber(unprotectedHeader, pnOffset, pnLen);
        byte[] ctTag = Arrays.copyOfRange(packet, headerLen, packet.length);
        byte[] payload = QuicAead.decrypt(aead, keys.key(),
                QuicHeaderProtection.nonce(keys.iv(), packetNumber), unprotectedHeader, ctTag);
        return new Decrypted(wirePn, payload);
    }

    /**
     * The Retry integrity tag (RFC 9001 §5.8): AEAD_AES_128_GCM
     * encryption of an EMPTY plaintext with the fixed retry key/nonce
     * over {@code uint8(ODCID len) ‖ ODCID ‖ Retry packet minus its
     * 16-byte tag} — the output is exactly the 16-byte tag.
     *
     * @param originalDcid the client's original DCID
     * @param retryPacketMinusTag the Retry packet with its trailing tag removed
     * @return the 16-byte Retry Integrity Tag
     */
    public static byte[] retryIntegrity(byte[] originalDcid, byte[] retryPacketMinusTag) {
        byte[] aad = new byte[1 + originalDcid.length + retryPacketMinusTag.length];
        aad[0] = (byte) originalDcid.length;
        System.arraycopy(originalDcid, 0, aad, 1, originalDcid.length);
        System.arraycopy(retryPacketMinusTag, 0, aad, 1 + originalDcid.length, retryPacketMinusTag.length);
        return QuicAead.encrypt(QuicAead.Algorithm.AEAD_AES_128_GCM,
                QuicKeySchedule.retryIntegrityKey(),
                QuicKeySchedule.retryIntegrityNonce(), aad, new byte[0]);
    }

    /**
     * The header-protection mask for a protected packet: taken from
     * the 16-byte sample at packet offset {@code pnOffset + 4}.
     */
    private static byte[] sampleMask(QuicAead.Algorithm aead, QuicKeySchedule.QuicTlsKeys keys,
                                     byte[] packet, int pnOffset) {
        int sampleEnd = pnOffset + 4 + QuicHeaderProtection.SAMPLE_LENGTH;
        if (packet.length < sampleEnd) {
            throw new QuicTlsException("packet too short for header protection: need "
                    + sampleEnd + " bytes, got " + packet.length
                    + " (RFC 9001 §5.5 — the sample is 16 bytes at pn_offset + 4)");
        }
        byte[] sample = Arrays.copyOfRange(packet, pnOffset + 4, sampleEnd);
        return QuicHeaderProtection.mask(aead, keys.hp(), sample);
    }
}
