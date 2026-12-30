package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicAead} — the RFC 8439 Appendix A.4
 * one-time-key vectors, the section 2.8.2 AEAD vector (114-byte payload,
 * counter-1 payload stream), the Appendix A.5 decryption vector, and the
 * RFC 9001 Appendix A.5 ChaCha20-Poly1305 short-header vector, extracted
 * from {@code doc/specs/rfc8439.txt} and {@code doc/specs/rfc9001.txt}.
 *
 * @since 0.1.0
 */
class QuicAeadTest {

    private static final String A4_1_KEY =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private static final String A4_1_NONCE =
            "000000000000000000000000";

    private static final String A4_1_OTK =
            "76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7";

    private static final String A4_2_KEY =
            "0000000000000000000000000000000000000000000000000000000000000001";

    private static final String A4_2_NONCE =
            "000000000000000000000002";

    private static final String A4_2_OTK =
            "ecfa254f845f647473d3cb140da9e87606cb33066c447b87bc2666dde3fbb739";

    private static final String A4_3_KEY =
            "1c9240a5eb55d38af333888604f6b5f0473917c1402b80099dca5cbc207075c0";

    private static final String A4_3_NONCE =
            "000000000000000000000002";

    private static final String A4_3_OTK =
            "965e3bc6f9ec7ed9560808f4d229f94b137ff275ca9b3fcbdd59deaad23310ae";

    private static final String S282_PT =
            "4c616469657320616e642047656e746c656d656e206f662074686520636c6173"
            + "73206f66202739393a204966204920636f756c64206f6666657220796f75206f"
            + "6e6c79206f6e652074697020666f7220746865206675747572652c2073756e73"
            + "637265656e20776f756c642062652069742e";

    private static final String S282_AAD =
            "50515253c0c1c2c3c4c5c6c7";

    private static final String S282_KEY =
            "808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f";

    private static final String S282_IV =
            "4041424344454647";

    private static final String S282_CONST =
            "07000000";

    private static final String S282_OTK =
            "7bac2b252db447af09b67a55a4e955840ae1d6731075d9eb2a9375783ed553ff";

    private static final String S282_CT =
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d6"
            + "3dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b36"
            + "92ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc"
            + "3ff4def08e4b7a9de576d26586cec64b6116";

    private static final String A5_KEY =
            "1c9240a5eb55d38af333888604f6b5f0473917c1402b80099dca5cbc207075c0";

    private static final String A5_CT =
            "64a0861575861af460f062c79be643bd5e805cfd345cf389f108670ac76c8cb2"
            + "4c6cfc18755d43eea09ee94e382d26b0bdb7b73c321b0100d4f03b7f355894cf"
            + "332f830e710b97ce98c8a84abd0b948114ad176e008d33bd60f982b1ff37c855"
            + "9797a06ef4f0ef61c186324e2b3506383606907b6a7c02b0f9f6157b53c867e4"
            + "b9166c767b804d46a59b5216cde7a4e99040c5a40433225ee282a1b0a06c523e"
            + "af4534d7f83fa1155b0047718cbc546a0d072b04b3564eea1b422273f548271a"
            + "0bb2316053fa76991955ebd63159434ecebb4e466dae5a1073a6727627097a10"
            + "49e617d91d361094fa68f0ff77987130305beaba2eda04df997b714d6c6f2c29"
            + "a6ad5cb4022b02709b";

    private static final String A5_NONCE =
            "000000000102030405060708";

    private static final String A5_AAD =
            "f33388860000000000004e91";

    private static final String A5_TAG =
            "eead9d67890cbb22392336fea1851f38";

    private static final String A5_OTK =
            "bdf04aa95ce4de8995b14bb6a18fecaf26478f50c054f563dbc0a21e261572aa";

    private static final String A5_PT =
            "496e7465726e65742d4472616674732061726520647261667420646f63756d65"
            + "6e74732076616c696420666f722061206d6178696d756d206f6620736978206d"
            + "6f6e74687320616e64206d617920626520757064617465642c207265706c6163"
            + "65642c206f72206f62736f6c65746564206279206f7468657220646f63756d65"
            + "6e747320617420616e792074696d652e20497420697320696e617070726f7072"
            + "6961746520746f2075736520496e7465726e65742d4472616674732061732072"
            + "65666572656e6365206d6174657269616c206f7220746f206369746520746865"
            + "6d206f74686572207468616e206173202fe2809c776f726b20696e2070726f67"
            + "726573732e2fe2809d";

    private static final String R9001_KEY =
            "c6d98ff3441c3fe1b2182094f69caa2ed4b716b65488960a7a984979fb23e1c8";

    private static final String R9001_IV =
            "e0459b3474bdd0e44a41c144";

    private static final String R9001_NONCE =
            "e0459b3474bdd0e46d417eb0";

    private static final String R9001_HDR =
            "4200bff4";

    private static final String R9001_PT =
            "01";

    private static final String R9001_CT =
            "655e5cd55c41f69080575d7999c25a5bfb";

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hx(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    // RFC 8439 Appendix A.4: the 32-byte one-time Poly1305 key is the
    // first 32 bytes of the counter-0 block

    @Test
    void testPoly1305Key1() {
        assertThat(hx(QuicAead.poly1305Key(bytes(A4_1_KEY), bytes(A4_1_NONCE)))).isEqualTo(A4_1_OTK);
    }

    @Test
    void testPoly1305Key2() {
        assertThat(hx(QuicAead.poly1305Key(bytes(A4_2_KEY), bytes(A4_2_NONCE)))).isEqualTo(A4_2_OTK);
    }

    @Test
    void testPoly1305Key3() {
        assertThat(hx(QuicAead.poly1305Key(bytes(A4_3_KEY), bytes(A4_3_NONCE)))).isEqualTo(A4_3_OTK);
    }

    // RFC 8439 section 2.8.2: the 114-byte AEAD test (nonce = 7-byte
    // constant || 5-byte IV; the payload stream starts at block counter 1)

    @Test
    void testAeadSection282OneTimeKey() {
        byte[] nonce = concat(S282_CONST, S282_IV);
        assertThat(hx(QuicAead.poly1305Key(bytes(S282_KEY), nonce))).isEqualTo(S282_OTK);
    }

    @Test
    void testAeadSection282Encrypt() {
        byte[] nonce = concat(S282_CONST, S282_IV);
        byte[] out = QuicAead.encrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(S282_KEY), nonce, bytes(S282_AAD), bytes(S282_PT));
        // the spec prints the ciphertext; the output is ciphertext || tag
        assertThat(hx(java.util.Arrays.copyOf(out, S282_PT.length() / 2))).isEqualTo(S282_CT);
        assertThat(out).hasSize(S282_PT.length() / 2 + QuicAead.TAG_LENGTH);
    }

    @Test
    void testAeadSection282DecryptRoundTrip() {
        byte[] nonce = concat(S282_CONST, S282_IV);
        byte[] out = QuicAead.encrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(S282_KEY), nonce, bytes(S282_AAD), bytes(S282_PT));
        assertThat(hx(QuicAead.decrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(S282_KEY), nonce, bytes(S282_AAD), out))).isEqualTo(S282_PT);
    }

    // RFC 8439 Appendix A.5: the 265-byte decryption vector

    @Test
    void testAeadA5OneTimeKey() {
        assertThat(hx(QuicAead.poly1305Key(bytes(A5_KEY), bytes(A5_NONCE)))).isEqualTo(A5_OTK);
    }

    @Test
    void testAeadA5Tag() {
        byte[] expected = QuicPoly1305.tag(
                QuicAead.poly1305Key(bytes(A5_KEY), bytes(A5_NONCE)),
                QuicAead.macData(bytes(A5_AAD), bytes(A5_CT)));
        assertThat(hx(expected)).isEqualTo(A5_TAG);
    }

    @Test
    void testAeadA5Decrypt() {
        // Appendix A.5 prints the tag as a SEPARATE field: the input to
        // decrypt is C (265 bytes) || TAG (16 bytes)
        byte[] ctTag = new byte[A5_CT.length() / 2 + QuicAead.TAG_LENGTH];
        System.arraycopy(bytes(A5_CT), 0, ctTag, 0, A5_CT.length() / 2);
        System.arraycopy(bytes(A5_TAG), 0, ctTag, A5_CT.length() / 2, QuicAead.TAG_LENGTH);
        assertThat(hx(QuicAead.decrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(A5_KEY), bytes(A5_NONCE), bytes(A5_AAD), ctTag))).isEqualTo(A5_PT);
    }

    // RFC 9001 Appendix A.5: the ChaCha20-Poly1305 short-header vector

    @Test
    void testRfc9001A5Encrypt() {
        byte[] out = QuicAead.encrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(R9001_KEY), bytes(R9001_NONCE), bytes(R9001_HDR), bytes(R9001_PT));
        assertThat(hx(out)).isEqualTo(R9001_CT);
    }

    @Test
    void testRfc9001A5Decrypt() {
        assertThat(hx(QuicAead.decrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(R9001_KEY), bytes(R9001_NONCE), bytes(R9001_HDR), bytes(R9001_CT)))).isEqualTo(R9001_PT);
    }

    @Test
    void testDecryptRejectsTamperedTag() {
        byte[] out = QuicAead.encrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(R9001_KEY), bytes(R9001_NONCE), bytes(R9001_HDR), bytes(R9001_PT));
        out[out.length - 1] ^= 1;
        assertThatThrownBy(() -> QuicAead.decrypt(QuicAead.Algorithm.AEAD_CHACHA20_POLY1305,
                bytes(R9001_KEY), bytes(R9001_NONCE), bytes(R9001_HDR), out))
                .isInstanceOf(QuicTlsException.class)
                .hasMessageContaining("tag mismatch");
    }

    @Test
    void testDecryptRejectsTamperedTagAesGcm() {
        byte[] key = new byte[16];
        byte[] nonce = new byte[12];
        byte[] out = QuicAead.encrypt(QuicAead.Algorithm.AEAD_AES_128_GCM,
                key, nonce, new byte[5], new byte[] {1, 2, 3});
        out[out.length - 1] ^= 1;
        assertThatThrownBy(() -> QuicAead.decrypt(QuicAead.Algorithm.AEAD_AES_128_GCM,
                key, nonce, new byte[5], out))
                .isInstanceOf(QuicTlsException.class)
                .hasMessageContaining("tag mismatch");
    }

    private static byte[] concat(String a, String b) {
        byte[] x = bytes(a);
        byte[] y = bytes(b);
        byte[] c = new byte[x.length + y.length];
        System.arraycopy(x, 0, c, 0, x.length);
        System.arraycopy(y, 0, c, x.length, y.length);
        return c;
    }
}
