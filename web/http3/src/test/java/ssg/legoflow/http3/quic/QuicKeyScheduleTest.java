package ssg.legoflow.http3.quic;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * Golden-vector pins for {@link QuicKeySchedule} — every derived value
 * of RFC 9001 Appendix A.1 (initial secret, client/server initial
 * secrets, both roles' key/iv/hp), the five HkdfLabel info encodings,
 * the A.5 key/iv/hp/ku derivation, the section 5.2 initial salt, and the
 * section 5.8 retry constants, extracted from
 * {@code doc/specs/rfc9001.txt}.
 *
 * @since 0.1.0
 */
class QuicKeyScheduleTest {

    private static final String SALT =
            "38762cf7f55934b34d179ae6a4c80cadccbb7f0a";

    private static final String LINFO_CLIENT_IN =
            "00200f746c73313320636c69656e7420696e00";

    private static final String LINFO_SERVER_IN =
            "00200f746c7331332073657276657220696e00";

    private static final String LINFO_QUIC_KEY =
            "00100e746c7331332071756963206b657900";

    private static final String LINFO_QUIC_IV =
            "000c0d746c733133207175696320697600";

    private static final String LINFO_QUIC_HP =
            "00100d746c733133207175696320687000";

    private static final String A1_INITIAL_SECRET =
            "7db5df06e7a69e432496adedb00851923595221596ae2ae9fb8115c1e9ed0a44";

    private static final String A1_CLIENT_SECRET =
            "c00cf151ca5be075ed0ebfb5c80323c42d6b7db67881289af4008f1f6c357aea";

    private static final String A1_CLIENT_KEY =
            "1f369613dd76d5467730efcbe3b1a22d";

    private static final String A1_CLIENT_IV =
            "fa044b2f42a3fd3b46fb255c";

    private static final String A1_CLIENT_HP =
            "9f50449e04a0e810283a1e9933adedd2";

    private static final String A1_SERVER_SECRET =
            "3c199828fd139efd216c155ad844cc81fb82fa8d7446fa7d78be803acdda951b";

    private static final String A1_SERVER_KEY =
            "cf3a5331653c364c88f0f379b6067e37";

    private static final String A1_SERVER_IV =
            "0ac1493ca1905853b0bba03e";

    private static final String A1_SERVER_HP =
            "c206b8d9b9f0f37644430b490eeaa314";

    private static final String RETRY_KEY =
            "be0c690b9f66575a1d766b54e368c84e";

    private static final String RETRY_NONCE =
            "461599d35d632bf2239825bb";

    private static final String R9001_SECRET =
            "9ac312a7f877468ebe69422748ad00a15443f18203a07d6060f688f30f21632b";

    private static final String R9001_KEY =
            "c6d98ff3441c3fe1b2182094f69caa2ed4b716b65488960a7a984979fb23e1c8";

    private static final String R9001_IV =
            "e0459b3474bdd0e44a41c144";

    private static final String R9001_HP =
            "25a282b9e82f06f21f488917a4fc8f1b73573685608597d0efcb076b0ab7a7a4";

    private static final String R9001_KU =
            "1223504755036d556342ee9361d253421a826c9ecdf3c7148684b36b714881f9";

    private static final byte[] DCID = HexFormat.of().parseHex("8394c8f03e515708");

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hx(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    // RFC 9001 section 5.2: the initial salt

    @Test
    void testInitialSalt() {
        assertThat(hx(QuicKeySchedule.INITIAL_SALT)).isEqualTo(SALT);
    }

    // RFC 9001 Appendix A.1: the HkdfLabel info byte strings in the
    // printed form (uint16 Length | uint8 label-len | "tls13 "++label |
    // uint8 context-len) — the classic RFC 8446 form does NOT reproduce
    // the A.1 values (Protocol Fix Discipline: the golden vectors win)

    @Test
    void testLabelInfoClientIn() {
        assertThat(hx(QuicKeySchedule.labelInfo(32, "client in"))).isEqualTo(LINFO_CLIENT_IN);
    }

    @Test
    void testLabelInfoServerIn() {
        assertThat(hx(QuicKeySchedule.labelInfo(32, "server in"))).isEqualTo(LINFO_SERVER_IN);
    }

    @Test
    void testLabelInfoQuicKey() {
        assertThat(hx(QuicKeySchedule.labelInfo(16, "quic key"))).isEqualTo(LINFO_QUIC_KEY);
    }

    @Test
    void testLabelInfoQuicIv() {
        assertThat(hx(QuicKeySchedule.labelInfo(12, "quic iv"))).isEqualTo(LINFO_QUIC_IV);
    }

    @Test
    void testLabelInfoQuicHp() {
        assertThat(hx(QuicKeySchedule.labelInfo(16, "quic hp"))).isEqualTo(LINFO_QUIC_HP);
    }

    // RFC 9001 Appendix A.1: the initial secret and both roles' key/iv/hp

    @Test
    void testInitialSecret() {
        assertThat(hx(QuicKeySchedule.initialSecret(DCID))).isEqualTo(A1_INITIAL_SECRET);
    }

    @Test
    void testClientInitialKeys() {
        assertThat(hx(QuicKeySchedule.initialSecret(bytes(A1_INITIAL_SECRET), true))).isEqualTo(A1_CLIENT_SECRET);
        var keys = QuicKeySchedule.initialKeys(DCID, true);
        assertThat(hx(keys.key())).isEqualTo(A1_CLIENT_KEY);
        assertThat(hx(keys.iv())).isEqualTo(A1_CLIENT_IV);
        assertThat(hx(keys.hp())).isEqualTo(A1_CLIENT_HP);
    }

    @Test
    void testServerInitialKeys() {
        assertThat(hx(QuicKeySchedule.initialSecret(bytes(A1_INITIAL_SECRET), false))).isEqualTo(A1_SERVER_SECRET);
        var keys = QuicKeySchedule.initialKeys(DCID, false);
        assertThat(hx(keys.key())).isEqualTo(A1_SERVER_KEY);
        assertThat(hx(keys.iv())).isEqualTo(A1_SERVER_IV);
        assertThat(hx(keys.hp())).isEqualTo(A1_SERVER_HP);
    }

    // RFC 9001 Appendix A.5: 1-RTT-style derivation from a TLS secret
    // (32-byte keys) + the "quic ku" key update

    @Test
    void testDeriveAeadKeysA5() {
        var keys = QuicKeySchedule.deriveAeadKeys(bytes(R9001_SECRET), 32);
        assertThat(hx(keys.key())).isEqualTo(R9001_KEY);
        assertThat(hx(keys.iv())).isEqualTo(R9001_IV);
        assertThat(hx(keys.hp())).isEqualTo(R9001_HP);
    }

    @Test
    void testKeyUpdateA5() {
        assertThat(hx(QuicKeySchedule.keyUpdate(bytes(R9001_SECRET)))).isEqualTo(R9001_KU);
    }

    // RFC 9001 section 5.8: the retry integrity constants (derived from
    // the fixed retry secret, pinned against the printed values)

    @Test
    void testRetryIntegrityKey() {
        assertThat(hx(QuicKeySchedule.retryIntegrityKey())).isEqualTo(RETRY_KEY);
    }

    @Test
    void testRetryIntegrityNonce() {
        assertThat(hx(QuicKeySchedule.retryIntegrityNonce())).isEqualTo(RETRY_NONCE);
    }
}
