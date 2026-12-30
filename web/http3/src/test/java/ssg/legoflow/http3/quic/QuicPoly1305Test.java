package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicPoly1305} — all eleven Poly1305
 * vectors of RFC 8439 Appendix A.3 (the four classic tags plus the seven
 * supplementary R/S/data/tag sets), extracted from
 * {@code doc/specs/rfc8439.txt}.
 *
 * @since 0.1.0
 */
class QuicPoly1305Test {

    private static final String A3_1_KEY =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private static final String A3_1_TEXT =
            "0000000000000000000000000000000000000000000000000000000000000000"
            + "0000000000000000000000000000000000000000000000000000000000000000";

    private static final String A3_1_TAG =
            "00000000000000000000000000000000";

    private static final String A3_2_KEY =
            "0000000000000000000000000000000036e5f6b5c5e06070f0efca96227a863e";

    private static final String A3_2_TEXT =
            "416e79207375626d697373696f6e20746f20746865204945544620696e74656e"
            + "6465642062792074686520436f6e7472696275746f7220666f72207075626c69"
            + "636174696f6e20617320616c6c206f722070617274206f6620616e2049455446"
            + "20496e7465726e65742d4472616674206f722052464320616e6420616e792073"
            + "746174656d656e74206d6164652077697468696e2074686520636f6e74657874"
            + "206f6620616e204945544620616374697669747920697320636f6e7369646572"
            + "656420616e20224945544620436f6e747269627574696f6e222e205375636820"
            + "73746174656d656e747320696e636c756465206f72616c2073746174656d656e"
            + "747320696e20494554462073657373696f6e732c2061732077656c6c20617320"
            + "7772697474656e20616e6420656c656374726f6e696320636f6d6d756e696361"
            + "74696f6e73206d61646520617420616e792074696d65206f7220706c6163652c"
            + "207768696368206172652061646472657373656420746f";

    private static final String A3_2_TAG =
            "36e5f6b5c5e06070f0efca96227a863e";

    private static final String A3_3_KEY =
            "36e5f6b5c5e06070f0efca96227a863e00000000000000000000000000000000";

    private static final String A3_3_TEXT =
            "416e79207375626d697373696f6e20746f20746865204945544620696e74656e"
            + "6465642062792074686520436f6e7472696275746f7220666f72207075626c69"
            + "636174696f6e20617320616c6c206f722070617274206f6620616e2049455446"
            + "20496e7465726e65742d4472616674206f722052464320616e6420616e792073"
            + "746174656d656e74206d6164652077697468696e2074686520636f6e74657874"
            + "206f6620616e204945544620616374697669747920697320636f6e7369646572"
            + "656420616e20224945544620436f6e747269627574696f6e222e205375636820"
            + "73746174656d656e747320696e636c756465206f72616c2073746174656d656e"
            + "747320696e20494554462073657373696f6e732c2061732077656c6c20617320"
            + "7772697474656e20616e6420656c656374726f6e696320636f6d6d756e696361"
            + "74696f6e73206d61646520617420616e792074696d65206f7220706c6163652c"
            + "207768696368206172652061646472657373656420746f";

    private static final String A3_3_TAG =
            "f3477e7cd95417af89a6b8794c310cf0";

    private static final String A3_4_KEY =
            "1c9240a5eb55d38af333888604f6b5f0473917c1402b80099dca5cbc207075c0";

    private static final String A3_4_TEXT =
            "2754776173206272696c6c69672c20616e642074686520736c6974687920746f"
            + "7665730a446964206779726520616e642067696d626c6520696e207468652077"
            + "6162653a0a416c6c206d696d737920776572652074686520626f726f676f7665"
            + "732c0a416e6420746865206d6f6d65207261746873206f757467726162652e";

    private static final String A3_4_TAG =
            "4541669a7eaaee61e708dc7cbcc5eb62";

    private static final String A3S_5_RS =
            "0200000000000000000000000000000000000000000000000000000000000000";

    private static final String A3S_5_DATA =
            "ffffffffffffffffffffffffffffffff";

    private static final String A3S_5_TAG =
            "03000000000000000000000000000000";

    private static final String A3S_6_RS =
            "02000000000000000000000000000000ffffffffffffffffffffffffffffffff";

    private static final String A3S_6_DATA =
            "02000000000000000000000000000000";

    private static final String A3S_6_TAG =
            "03000000000000000000000000000000";

    private static final String A3S_7_RS =
            "0100000000000000000000000000000000000000000000000000000000000000";

    private static final String A3S_7_DATA =
            "fffffffffffffffffffffffffffffffff0ffffffffffffffffffffffffffffff"
            + "11000000000000000000000000000000";

    private static final String A3S_7_TAG =
            "05000000000000000000000000000000";

    private static final String A3S_8_RS =
            "0100000000000000000000000000000000000000000000000000000000000000";

    private static final String A3S_8_DATA =
            "fffffffffffffffffffffffffffffffffbfefefefefefefefefefefefefefefe"
            + "01010101010101010101010101010101";

    private static final String A3S_8_TAG =
            "00000000000000000000000000000000";

    private static final String A3S_9_RS =
            "0200000000000000000000000000000000000000000000000000000000000000";

    private static final String A3S_9_DATA =
            "fdffffffffffffffffffffffffffffff";

    private static final String A3S_9_TAG =
            "faffffffffffffffffffffffffffffff";

    private static final String A3S_10_RS =
            "0100000000000000040000000000000000000000000000000000000000000000";

    private static final String A3S_10_DATA =
            "e33594d7505e43b900000000000000003394d7505e4379cd0100000000000000"
            + "0000000000000000000000000000000001000000000000000000000000000000";

    private static final String A3S_10_TAG =
            "14000000000000005500000000000000";

    private static final String A3S_11_RS =
            "0100000000000000040000000000000000000000000000000000000000000000";

    private static final String A3S_11_DATA =
            "e33594d7505e43b900000000000000003394d7505e4379cd0100000000000000"
            + "00000000000000000000000000000000";

    private static final String A3S_11_TAG =
            "13000000000000000000000000000000";

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hx(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static void checkTag(String key, String data, String want) {
        assertThat(hx(QuicPoly1305.tag(bytes(key), bytes(data)))).isEqualTo(want);
    }

    // RFC 8439 Appendix A.3: the four classic Poly1305 vectors

    @Test
    void testTagClassic1() {
        checkTag(A3_1_KEY, A3_1_TEXT, A3_1_TAG);
    }

    @Test
    void testTagClassic2() {
        checkTag(A3_2_KEY, A3_2_TEXT, A3_2_TAG);
    }

    @Test
    void testTagClassic3() {
        checkTag(A3_3_KEY, A3_3_TEXT, A3_3_TAG);
    }

    @Test
    void testTagClassic4() {
        checkTag(A3_4_KEY, A3_4_TEXT, A3_4_TAG);
    }

    // RFC 8439 Appendix A.3: the seven supplementary R/S/data/tag sets —
    // these pin the little-endian ordering of the r and s key halves and
    // of the message blocks (a big-endian read yields a different tag).

    @Test
    void testTagSupplementary5() {
        checkTag(A3S_5_RS, A3S_5_DATA, A3S_5_TAG);
    }

    @Test
    void testTagSupplementary6() {
        checkTag(A3S_6_RS, A3S_6_DATA, A3S_6_TAG);
    }

    @Test
    void testTagSupplementary7() {
        checkTag(A3S_7_RS, A3S_7_DATA, A3S_7_TAG);
    }

    @Test
    void testTagSupplementary8() {
        checkTag(A3S_8_RS, A3S_8_DATA, A3S_8_TAG);
    }

    @Test
    void testTagSupplementary9() {
        checkTag(A3S_9_RS, A3S_9_DATA, A3S_9_TAG);
    }

    @Test
    void testTagSupplementary10() {
        checkTag(A3S_10_RS, A3S_10_DATA, A3S_10_TAG);
    }

    @Test
    void testTagSupplementary11() {
        checkTag(A3S_11_RS, A3S_11_DATA, A3S_11_TAG);
    }

    @Test
    void testTagEmptyMessageIsS() {
        // RFC 8439 §2.5.1: an empty message has zero blocks, so the tag
        // is s — the little-endian second key half (s < p, no reduction)
        assertThat(QuicPoly1305.tag(bytes(A3_1_KEY), new byte[0]))
                .isEqualTo(java.util.Arrays.copyOfRange(bytes(A3_1_KEY), 16, 32));
    }

    @Test
    void testTagLengthAndKeyValidation() {
        assertThat(QuicPoly1305.tag(bytes(A3_1_KEY), new byte[0])).hasSize(QuicPoly1305.TAG_LENGTH);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> QuicPoly1305.tag(new byte[16], new byte[0]));
    }
}
