package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicChaCha20} — the RFC 8439 §2.3.2
 * block-function vector (the IETF 16/12/8/7 quarter-round, little-endian
 * state serialization), the Appendix A.1 keystream (zero key/nonce,
 * counters 0-1), and the A.1 #3/#4/#5 block vectors (a non-zero key byte,
 * a non-zero key, and a non-zero nonce). The AEAD-level pins in
 * {@link QuicAeadTest} build on this block; these pin the block itself.
 *
 * @since 0.1.0
 */
class QuicChaCha20Test {

    // RFC 8439 §2.3.2: key 00..1f, counter 1, nonce 000000090000004a00000000
    private static final String S232_KEY =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
    private static final String S232_NONCE = "000000090000004a00000000";
    private static final String S232_BLOCK =
            "10f1e7e4d13b5915500fdd1fa32071c4c7d1f4c733c068030422aa9ac3d46c4e"
            + "d2826446079faa0914c2d705d98b02a2b5129cd1de164eb9cbd083e8a2503c4e";

    // RFC 8439 A.1 #1-#2: zero key, zero nonce, counters 0-1, 128-byte stream
    private static final String A1_ZERO_KEY = "0000000000000000000000000000000000000000000000000000000000000000";
    private static final String A1_ZERO_NONCE = "000000000000000000000000";
    private static final String A1_KEYSTREAM =
            "76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7"
            + "da41597c5157488d7724e03fb8d84a376a43b8f41518a11cc387b669b2ee6586"
            + "9f07e7be5551387a98ba977c732d080dcb0f29a048e3656912c6533e32ee7aed"
            + "29b721769ce64e43d57133b074d839d531ed1f28510afb45ace10a1f4b794d6f";

    // RFC 8439 A.1 #3: key with byte 31 = 01, counter 1, zero nonce
    private static final String A1V3_KEY = "0000000000000000000000000000000000000000000000000000000000000001";
    private static final String A1V3_BLOCK =
            "3aeb5224ecf849929b9d828db1ced4dd832025e8018b8160b82284f3c949aa5a"
            + "8eca00bbb4a73bdad192b5c42f73f2fd4e273644c8b36125a64addeb006c13a0";

    // RFC 8439 A.1 #4: key 00ff0000.., counter 2, zero nonce
    private static final String A1V4_KEY = "00ff000000000000000000000000000000000000000000000000000000000000";
    private static final String A1V4_BLOCK =
            "72d54dfbf12ec44b362692df94137f328fea8da73990265ec1bbbea1ae9af0ca"
            + "13b25aa26cb4a648cb9b9d1be65b2c0924a66c54d545ec1b7374f4872e99f096";

    // RFC 8439 A.1 #5: zero key, counter 0, nonce 02
    private static final String A1V5_NONCE = "000000000000000000000002";
    private static final String A1V5_BLOCK =
            "c2c64d378cd536374ae204b9ef933fcd1a8b2288b3dfa49672ab765b54ee27c7"
            + "8a970e0e955c14f3a88e741b97c286f75f8fc299e8148362fa198a39531bed6d";

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    @Test
    void testBlockSection232() {
        byte[] out = new byte[QuicChaCha20.BLOCK_SIZE];
        QuicChaCha20.block(bytes(S232_KEY), 1, bytes(S232_NONCE), out);
        assertThat(HexFormat.of().formatHex(out)).isEqualTo(S232_BLOCK);
    }

    @Test
    void testKeystreamA1Counters0To1() {
        byte[] out = new byte[128];
        QuicChaCha20.keystream(bytes(A1_ZERO_KEY), 0, bytes(A1_ZERO_NONCE), out, 0, 128);
        assertThat(HexFormat.of().formatHex(out)).isEqualTo(A1_KEYSTREAM);
    }

    @Test
    void testBlockA1Vector3KeyByte31() {
        byte[] out = new byte[QuicChaCha20.BLOCK_SIZE];
        QuicChaCha20.block(bytes(A1V3_KEY), 1, bytes(A1_ZERO_NONCE), out);
        assertThat(HexFormat.of().formatHex(out)).isEqualTo(A1V3_BLOCK);
    }

    @Test
    void testBlockA1Vector4NonZeroKey() {
        byte[] out = new byte[QuicChaCha20.BLOCK_SIZE];
        QuicChaCha20.block(bytes(A1V4_KEY), 2, bytes(A1_ZERO_NONCE), out);
        assertThat(HexFormat.of().formatHex(out)).isEqualTo(A1V4_BLOCK);
    }

    @Test
    void testBlockA1Vector5NonZeroNonce() {
        byte[] out = new byte[QuicChaCha20.BLOCK_SIZE];
        QuicChaCha20.block(bytes(A1_ZERO_KEY), 0, bytes(A1V5_NONCE), out);
        assertThat(HexFormat.of().formatHex(out)).isEqualTo(A1V5_BLOCK);
    }

    @Test
    void testInputValidation() {
        byte[] out = new byte[QuicChaCha20.BLOCK_SIZE];
        assertThatIllegalArgumentException()
                .isThrownBy(() -> QuicChaCha20.block(new byte[16], 0, bytes(A1_ZERO_NONCE), out));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> QuicChaCha20.block(bytes(A1_ZERO_KEY), 0, new byte[11], out));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> QuicChaCha20.keystreamBlock(bytes(A1_ZERO_KEY), 0, bytes(A1_ZERO_NONCE), 65));
    }
}
