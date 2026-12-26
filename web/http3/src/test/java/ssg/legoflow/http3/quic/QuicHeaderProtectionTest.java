package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicHeaderProtection} — the RFC 9001
 * A.2/A.3 AES-ECB masks, the A.5 ChaCha20 mask, the A.5 nonce
 * derivation, and the header masking of A.2 (4-bit long header), A.3
 * (2-byte PN) and A.5 (5-bit short header), extracted from
 * {@code doc/specs/rfc9001.txt}.
 *
 * @since 0.1.0
 */
class QuicHeaderProtectionTest {

    private static final String A1_CLIENT_HP =
            "9f50449e04a0e810283a1e9933adedd2";

    private static final String A1_SERVER_HP =
            "c206b8d9b9f0f37644430b490eeaa314";

    private static final String A2_SAMPLE =
            "d1b1c98dd7689fb8ec11d242b123dc9b";

    private static final String A2_MASK =
            "437b9aec36";

    private static final String A2_HDR =
            "c300000001088394c8f03e5157080000449e00000002";

    private static final String A2_HDRP =
            "c000000001088394c8f03e5157080000449e7b9aec34";

    private static final String A3SAMPLE =
            "2cd0991cd25b0aac406a5816b6394100";

    private static final String A3MASK =
            "2ec0d8356a";

    private static final String A3HDR =
            "c1000000010008f067a5502a4262b50040750001";

    private static final String A3HDRP =
            "cf000000010008f067a5502a4262b5004075c0d9";

    private static final String R9001_IV =
            "e0459b3474bdd0e44a41c144";

    private static final String R9001_HP =
            "25a282b9e82f06f21f488917a4fc8f1b73573685608597d0efcb076b0ab7a7a4";

    private static final String R9001_NONCE =
            "e0459b3474bdd0e46d417eb0";

    private static final String R9001_SAMPLE =
            "5e5cd55c41f69080575d7999c25a5bfb";

    private static final String R9001_MASK =
            "aefefe7d03";

    private static final String R9001_HDR =
            "4200bff4";

    private static final String R9001_HDRP =
            "4cfe4189";

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hx(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    // RFC 9001 section 5.3: the nonce is the iv XOR the full packet
    // number left-padded to 12 bytes (A.5: pn 654360564)

    @Test
    void testNonceRfc9001A5() {
        assertThat(hx(QuicHeaderProtection.nonce(bytes(R9001_IV), 654360564L))).isEqualTo(R9001_NONCE);
    }

    // RFC 9001 Appendix A.2: the client Initial AES-ECB mask

    @Test
    void testMaskAesClientInitial() {
        assertThat(hx(QuicHeaderProtection.mask(QuicAead.Algorithm.AEAD_AES_128_GCM,
                bytes(A1_CLIENT_HP), bytes(A2_SAMPLE)))).isEqualTo(A2_MASK);
    }

    // RFC 9001 Appendix A.3: the server Initial AES-ECB mask

    @Test
    void testMaskAesServerInitial() {
        assertThat(hx(QuicHeaderProtection.mask(QuicAead.Algorithm.AEAD_AES_128_GCM,
                bytes(A1_SERVER_HP), bytes(A3SAMPLE)))).isEqualTo(A3MASK);
    }

    // RFC 9001 Appendix A.5: the ChaCha20 mask (keystream with
    // counter = sample[0..4) little-endian, nonce = sample[4..16))

    @Test
    void testMaskChaCha20() {
        assertThat(hx(QuicHeaderProtection.mask(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(R9001_HP), bytes(R9001_SAMPLE)))).isEqualTo(R9001_MASK);
    }

    // A.2: the long header — byte 0 low 4 bits + 4-byte PN at offset 18

    @Test
    void testApplyMaskLongHeaderClient() {
        byte[] h = bytes(A2_HDR);
        QuicHeaderProtection.applyMask(h, 18, 4, true, bytes(A2_MASK));
        assertThat(hx(h)).isEqualTo(A2_HDRP);
    }

    // A.3: the long header — byte 0 low 4 bits + 2-byte PN at offset 18

    @Test
    void testApplyMaskLongHeaderServer() {
        byte[] h = bytes(A3HDR);
        QuicHeaderProtection.applyMask(h, 18, 2, true, bytes(A3MASK));
        assertThat(hx(h)).isEqualTo(A3HDRP);
    }

    // A.5: the short header — byte 0 low 5 bits + 3-byte PN at offset 1

    @Test
    void testApplyMaskShortHeader() {
        byte[] h = bytes(R9001_HDR);
        QuicHeaderProtection.applyMask(h, 1, 3, false, bytes(R9001_MASK));
        assertThat(hx(h)).isEqualTo(R9001_HDRP);
    }

    // the packet number recovers from the protected header (the mask
    // XOR is the unmask): A.2 pn 2, A.3 pn 1, A.5 the truncated 3-byte
    // form of 654360564

    @Test
    void testUnmaskPacketNumber() {
        assertThat(QuicHeaderProtection.unmaskPacketNumber(bytes(A2_HDRP), 18, 4, bytes(A2_MASK))).isEqualTo(2L);
        assertThat(QuicHeaderProtection.unmaskPacketNumber(bytes(A3HDRP), 18, 2, bytes(A3MASK))).isEqualTo(1L);
        assertThat(QuicHeaderProtection.unmaskPacketNumber(bytes(R9001_HDRP), 1, 3, bytes(R9001_MASK)))
                .isEqualTo(654360564L & 0xFFFFFFL);
    }

    @Test
    void testUnmaskDoesNotMutateHeader() {
        byte[] h = bytes(A2_HDRP);
        QuicHeaderProtection.unmaskPacketNumber(h, 18, 4, bytes(A2_MASK));
        assertThat(hx(h)).isEqualTo(A2_HDRP);
    }
}
