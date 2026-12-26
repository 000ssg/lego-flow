package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicPacketProtection} — the full
 * RFC 9001 Appendix A.2 (1200-byte client Initial), A.3 (135-byte
 * server Initial), A.4 (Retry integrity) and A.5 (261-byte
 * ChaCha20-Poly1305 short-header) protected packets, reproduced
 * byte-for-byte by protect() and recovered by unprotect(), extracted
 * from {@code doc/specs/rfc9001.txt}.
 *
 * @since 0.1.0
 */
class QuicPacketProtectionTest {

    private static final String A1_CLIENT_KEY =
            "1f369613dd76d5467730efcbe3b1a22d";

    private static final String A1_CLIENT_IV =
            "fa044b2f42a3fd3b46fb255c";

    private static final String A1_CLIENT_HP =
            "9f50449e04a0e810283a1e9933adedd2";

    private static final String A1_SERVER_KEY =
            "cf3a5331653c364c88f0f379b6067e37";

    private static final String A1_SERVER_IV =
            "0ac1493ca1905853b0bba03e";

    private static final String A1_SERVER_HP =
            "c206b8d9b9f0f37644430b490eeaa314";

    private static final String A2_CRYPTO =
            "060040f1010000ed0303ebf8fa56f12939b9584a3896472ec40bb863cfd3e868"
            + "04fe3a47f06a2b69484c00000413011302010000c000000010000e00000b6578"
            + "616d706c652e636f6dff01000100000a00080006001d00170018001000070005"
            + "04616c706e000500050100000000003300260024001d00209370b2c9caa47fba"
            + "baf4559fedba753de171fa71f50f1ce15d43e994ec74d748002b000302030400"
            + "0d0010000e0403050306030203080408050806002d00020101001c0002400100"
            + "3900320408ffffffffffffffff05048000ffff07048000ffff08011001048000"
            + "75300901100f088394c8f03e51570806048000ffff";

    private static final String A2_HDR =
            "c300000001088394c8f03e5157080000449e00000002";

    private static final String A2_PACKET =
            "c000000001088394c8f03e5157080000449e7b9aec34d1b1c98dd7689fb8ec11"
            + "d242b123dc9bd8bab936b47d92ec356c0bab7df5976d27cd449f63300099f399"
            + "1c260ec4c60d17b31f8429157bb35a1282a643a8d2262cad67500cadb8e7378c"
            + "8eb7539ec4d4905fed1bee1fc8aafba17c750e2c7ace01e6005f80fcb7df6212"
            + "30c83711b39343fa028cea7f7fb5ff89eac2308249a02252155e2347b63d58c5"
            + "457afd84d05dfffdb20392844ae812154682e9cf012f9021a6f0be17ddd0c208"
            + "4dce25ff9b06cde535d0f920a2db1bf362c23e596d11a4f5a6cf3948838a3aec"
            + "4e15daf8500a6ef69ec4e3feb6b1d98e610ac8b7ec3faf6ad760b7bad1db4ba3"
            + "485e8a94dc250ae3fdb41ed15fb6a8e5eba0fc3dd60bc8e30c5c4287e53805db"
            + "059ae0648db2f64264ed5e39be2e20d82df566da8dd5998ccabdae053060ae6c"
            + "7b4378e846d29f37ed7b4ea9ec5d82e7961b7f25a9323851f681d582363aa5f8"
            + "9937f5a67258bf63ad6f1a0b1d96dbd4faddfcefc5266ba6611722395c906556"
            + "be52afe3f565636ad1b17d508b73d8743eeb524be22b3dcbc2c7468d54119c74"
            + "68449a13d8e3b95811a198f3491de3e7fe942b330407abf82a4ed7c1b311663a"
            + "c69890f4157015853d91e923037c227a33cdd5ec281ca3f79c44546b9d90ca00"
            + "f064c99e3dd97911d39fe9c5d0b23a229a234cb36186c4819e8b9c5927726632"
            + "291d6a418211cc2962e20fe47feb3edf330f2c603a9d48c0fcb5699dbfe58964"
            + "25c5bac4aee82e57a85aaf4e2513e4f05796b07ba2ee47d80506f8d2c25e50fd"
            + "14de71e6c418559302f939b0e1abd576f279c4b2e0feb85c1f28ff18f58891ff"
            + "ef132eef2fa09346aee33c28eb130ff28f5b766953334113211996d20011a198"
            + "e3fc433f9f2541010ae17c1bf202580f6047472fb36857fe843b19f5984009dd"
            + "c324044e847a4f4a0ab34f719595de37252d6235365e9b84392b061085349d73"
            + "203a4a13e96f5432ec0fd4a1ee65accdd5e3904df54c1da510b0ff20dcc0c77f"
            + "cb2c0e0eb605cb0504db87632cf3d8b4dae6e705769d1de354270123cb11450e"
            + "fc60ac47683d7b8d0f811365565fd98c4c8eb936bcab8d069fc33bd801b03ade"
            + "a2e1fbc5aa463d08ca19896d2bf59a071b851e6c239052172f296bfb5e724047"
            + "90a2181014f3b94a4e97d117b438130368cc39dbb2d198065ae3986547926cd2"
            + "162f40a29f0c3c8745c0f50fba3852e566d44575c29d39a03f0cda721984b6f4"
            + "40591f355e12d439ff150aab7613499dbd49adabc8676eef023b15b65bfc5ca0"
            + "6948109f23f350db82123535eb8a7433bdabcb909271a6ecbcb58b936a88cd4e"
            + "8f2e6ff5800175f113253d8fa9ca8885c2f552e657dc603f252e1a8e308f76f0"
            + "be79e2fb8f5d5fbbe2e30ecadd220723c8c0aea8078cdfcb3868263ff8f09400"
            + "54da48781893a7e49ad5aff4af300cd804a6b6279ab3ff3afb64491c85194aab"
            + "760d58a606654f9f4400e8b38591356fbf6425aca26dc85244259ff2b19c41b9"
            + "f96f3ca9ec1dde434da7d2d392b905ddf3d1f9af93d1af5950bd493f5aa731b4"
            + "056df31bd267b6b90a079831aaf579be0a39013137aac6d404f518cfd4684064"
            + "7e78bfe706ca4cf5e9c5453e9f7cfd2b8b4c8d169a44e55c88d4a9a7f9474241"
            + "e221af44860018ab0856972e194cd934";

    private static final String A3PT =
            "02000000000600405a020000560303eefce7f7b37ba1d1632e96677825ddf739"
            + "88cfc79825df566dc5430b9a045a1200130100002e00330024001d00209d3c94"
            + "0d89690b84d08a60993c144eca684d1081287c834d5311bcf32bb9da1a002b00"
            + "020304";

    private static final String A3HDR =
            "c1000000010008f067a5502a4262b50040750001";

    private static final String A3PACKET =
            "cf000000010008f067a5502a4262b5004075c0d95a482cd0991cd25b0aac406a"
            + "5816b6394100f37a1c69797554780bb38cc5a99f5ede4cf73c3ec2493a1839b3"
            + "dbcba3f6ea46c5b7684df3548e7ddeb9c3bf9c73cc3f3bded74b562bfb19fb84"
            + "022f8ef4cdd93795d77d06edbb7aaf2f58891850abbdca3d20398c276456cbc4"
            + "2158407dd074ee";

    private static final String A4RETRY =
            "ff000000010008f067a5502a4262b5746f6b656e04a265ba2eff4d829058fb3f"
            + "0f2496ba";

    private static final String R9001_SECRET =
            "9ac312a7f877468ebe69422748ad00a15443f18203a07d6060f688f30f21632b";

    private static final String R9001_KEY =
            "c6d98ff3441c3fe1b2182094f69caa2ed4b716b65488960a7a984979fb23e1c8";

    private static final String R9001_IV =
            "e0459b3474bdd0e44a41c144";

    private static final String R9001_HP =
            "25a282b9e82f06f21f488917a4fc8f1b73573685608597d0efcb076b0ab7a7a4";

    private static final String R9001_HDR =
            "4200bff4";

    private static final String R9001_PT =
            "01";

    private static final String R9001_CT =
            "655e5cd55c41f69080575d7999c25a5bfb";

    private static final String R9001_PACKET =
            "4cfe4189655e5cd55c41f69080575d7999c25a5bfb";

    private static final String R9001_SAMPLE =
            "5e5cd55c41f69080575d7999c25a5bfb";

    private static final byte[] DCID = HexFormat.of().parseHex("8394c8f03e515708");

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hx(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static QuicKeySchedule.QuicTlsKeys clientKeys() {
        return new QuicKeySchedule.QuicTlsKeys(bytes(A1_CLIENT_KEY), bytes(A1_CLIENT_IV), bytes(A1_CLIENT_HP));
    }

    private static QuicKeySchedule.QuicTlsKeys serverKeys() {
        return new QuicKeySchedule.QuicTlsKeys(bytes(A1_SERVER_KEY), bytes(A1_SERVER_IV), bytes(A1_SERVER_HP));
    }

    // RFC 9001 Appendix A.2: the 1200-byte client Initial — header (22
    // bytes: 4-byte PN at 18) + 1162-byte payload (245-byte CRYPTO frame
    // + PADDING frames) + 16-byte tag

    @Test
    void testClientInitialProtectedPacket() {
        byte[] payload = new byte[1162];
        System.arraycopy(bytes(A2_CRYPTO), 0, payload, 0, A2_CRYPTO.length() / 2);
        byte[] packet = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM,
                clientKeys(), bytes(A2_HDR), 18, 4, true, 2L, payload);
        assertThat(packet).hasSize(1200);
        assertThat(hx(packet)).isEqualTo(A2_PACKET);
    }

    @Test
    void testClientInitialUnprotectRoundTrip() {
        byte[] protectedPacket = bytes(A2_PACKET);
        var d = QuicPacketProtection.unprotect(QuicAead.Algorithm.AEAD_AES_128_GCM,
                clientKeys(), protectedPacket, 22, 18, 4, true, 2L);
        assertThat(d.wirePacketNumber()).isEqualTo(2L);
        byte[] payload = new byte[1162];
        System.arraycopy(bytes(A2_CRYPTO), 0, payload, 0, A2_CRYPTO.length() / 2);
        assertThat(d.payload()).isEqualTo(payload);
    }

    // RFC 9001 Appendix A.3: the 135-byte server Initial — header (20
    // bytes: 2-byte PN at 18) + 99-byte payload + 16-byte tag

    @Test
    void testServerInitialProtectedPacket() {
        byte[] packet = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_AES_128_GCM,
                serverKeys(), bytes(A3HDR), 18, 2, true, 1L, bytes(A3PT));
        assertThat(packet).hasSize(135);
        assertThat(hx(packet)).isEqualTo(A3PACKET);
    }

    @Test
    void testServerInitialUnprotectRoundTrip() {
        var d = QuicPacketProtection.unprotect(QuicAead.Algorithm.AEAD_AES_128_GCM,
                serverKeys(), bytes(A3PACKET), 20, 18, 2, true, 1L);
        assertThat(d.wirePacketNumber()).isEqualTo(1L);
        assertThat(d.payload()).isEqualTo(bytes(A3PT));
    }

    // RFC 9001 Appendix A.4: the Retry integrity tag — AEAD_AES_128_GCM
    // over ODCID || Retry-minus-tag with an empty plaintext

    @Test
    void testRetryIntegrity() {
        byte[] retry = bytes(A4RETRY);
        byte[] tag = QuicPacketProtection.retryIntegrity(DCID, java.util.Arrays.copyOf(retry, retry.length - 16));
        assertThat(tag).hasSize(16);
        assertThat(hx(tag)).isEqualTo(hx(java.util.Arrays.copyOfRange(retry, retry.length - 16, retry.length)));
    }

    // RFC 9001 Appendix A.5: the 21-byte ChaCha20-Poly1305 short-header
    // packet — header (4 bytes: 3-byte PN at 1, zero-length DCID) +
    // 1-byte payload + 16-byte tag; the full pn 654360564 is
    // transmitted truncated to 3 bytes

    @Test
    void testShortHeaderChaCha20Packet() {
        var keys = QuicKeySchedule.deriveAeadKeys(bytes(R9001_SECRET), 32);
        byte[] packet = QuicPacketProtection.protect(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                keys, bytes(R9001_HDR), 1, 3, false, 654360564L, bytes(R9001_PT));
        assertThat(packet).hasSize(21);
        assertThat(hx(packet)).isEqualTo(R9001_PACKET);
        // the sample is the 16 bytes at packet offset pnOffset + 4 = 5
        assertThat(hx(java.util.Arrays.copyOfRange(packet, 5, 21))).isEqualTo(R9001_SAMPLE);
    }

    @Test
    void testShortHeaderUnprotectRoundTrip() {
        var keys = QuicKeySchedule.deriveAeadKeys(bytes(R9001_SECRET), 32);
        var d = QuicPacketProtection.unprotect(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                keys, bytes(R9001_PACKET), 4, 1, 3, false, 654360564L);
        assertThat(d.wirePacketNumber()).isEqualTo(654360564L & 0xFFFFFFL);
        assertThat(d.payload()).isEqualTo(bytes(R9001_PT));
    }

    @Test
    void testUnprotectRejectsTamperedPacket() {
        var keys = QuicKeySchedule.deriveAeadKeys(bytes(R9001_SECRET), 32);
        byte[] packet = bytes(R9001_PACKET);
        packet[packet.length - 1] ^= 1;
        assertThatThrownBy(() -> QuicPacketProtection.unprotect(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                keys, packet, 4, 1, 3, false, 654360564L))
                .isInstanceOf(QuicTlsException.class);
    }

    @Test
    void testUnprotectRejectsShortPacket() {
        // the sample needs 21 bytes (pnOffset + 4 + 16); a shorter packet
        // fails loudly with the protocol citation, not an AIOOBE
        var keys = QuicKeySchedule.deriveAeadKeys(bytes(R9001_SECRET), 32);
        byte[] shortPacket = java.util.Arrays.copyOf(bytes(R9001_PACKET), 10);
        assertThatThrownBy(() -> QuicPacketProtection.unprotect(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                keys, shortPacket, 4, 1, 3, false, 654360564L))
                .isInstanceOf(QuicTlsException.class)
                .hasMessageContaining("too short for header protection");
    }
}
