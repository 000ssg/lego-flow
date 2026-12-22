package ssg.legoflow.media.sip.registration;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link SipDigest}.
 *
 * <p>Golden vectors are pinned from a live Asterisk 24.0.0 (pjsip 2.17)
 * exchange captured during the interop effort: the digest values below are
 * the exact ones Asterisk challenged with and ACCEPTED (200 OK) on the
 * re-sent REGISTER. Round-trip computation inside this codebase is not
 * proof — the acceptance is.
 */
class SipDigestTest {

    // Captured challenge: user 1000, realm "asterisk" (Asterisk default),
    // password secret1000, request-URI sip:1000@127.0.0.1:5060
    private static final String REALM = "asterisk";
    private static final String USER = "1000";
    private static final String PASS = "secret1000";
    private static final String NONCE = "1797949679/002da3c95f33e3804a2999886a2ba965";
    private static final String URI = "sip:1000@127.0.0.1:5060";
    private static final String REGISTER = "REGISTER";

    private static final String GOLDEN_HA1 = "126a31aa8f357cb0b001fbb8f38267df";
    private static final String GOLDEN_HA2 = "33794eac0f23d19120f1e4429d307c0d";
    // nc=00000001, cnonce=cK1, qop=auth — the value Asterisk accepted
    private static final String GOLDEN_QOP_RESPONSE = "fca231b5e073c97c0fcade3177794b16";
    // MD5(HA1:nonce:HA2)
    private static final String GOLDEN_NOQOP_RESPONSE = "d57a5638edba9d98bed4904771a5cba4";

    // The actual WWW-Authenticate line from Asterisk 24.0.0
    private static final String ASTERISK_CHALLENGE =
            "Digest realm=\"asterisk\",nonce=\"" + NONCE
                    + "\",opaque=\"1d944a9c1e66b92d121ba46c6162d39b\",algorithm=MD5,qop=\"auth\"";

    @Test
    void testHa1() {
        assertThat(SipDigest.ha1(USER, REALM, PASS)).isEqualTo(GOLDEN_HA1);
    }

    @Test
    void testHa2() {
        assertThat(SipDigest.ha2(REGISTER, URI)).isEqualTo(GOLDEN_HA2);
    }

    @Test
    void testResponseQop() {
        assertThat(SipDigest.response(GOLDEN_HA1, NONCE, "00000001", "cK1", "auth", GOLDEN_HA2))
                .isEqualTo(GOLDEN_QOP_RESPONSE);
    }

    @Test
    void testResponseNoQop() {
        // No qop: nc/cnonce are excluded from the hash entirely
        assertThat(SipDigest.response(GOLDEN_HA1, NONCE, "99999999", "ignored", null, GOLDEN_HA2))
                .isEqualTo(GOLDEN_NOQOP_RESPONSE);
        assertThat(SipDigest.response(GOLDEN_HA1, NONCE, "00000001", "cK1", "", GOLDEN_HA2))
                .isEqualTo(GOLDEN_NOQOP_RESPONSE);
    }

    @Test
    void testFormatCounter() {
        assertThat(SipDigest.formatCounter(1)).isEqualTo("00000001");
        assertThat(SipDigest.formatCounter(0)).isEqualTo("00000000");
        assertThat(SipDigest.formatCounter(123456789)).isEqualTo("123456789");
    }

    @Test
    void testParseChallenge() {
        var challenge = SipDigest.parseChallenge(ASTERISK_CHALLENGE);

        assertThat(challenge.realm()).isEqualTo(REALM);
        assertThat(challenge.nonce()).isEqualTo(NONCE);
        assertThat(challenge.qop()).isEqualTo("auth");
    }

    @Test
    void testParseChallengeNoQop() {
        var challenge = SipDigest.parseChallenge(
                "Digest realm=\"asterisk\", nonce=\"" + NONCE + "\", algorithm=MD5");

        assertThat(challenge.realm()).isEqualTo(REALM);
        assertThat(challenge.nonce()).isEqualTo(NONCE);
        assertThat(challenge.qop()).isNull();
    }

    @Test
    void testParseChallengeRejectsNonDigest() {
        assertThatThrownBy(() -> SipDigest.parseChallenge("Bearer realm=\"x\""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SipDigest.parseChallenge(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testAuthorizationHeaderQop() {
        var challenge = new SipDigest.Challenge(REALM, NONCE, "auth");
        assertThat(SipDigest.authorizationHeader(USER, PASS, REGISTER, URI, challenge, 1, "cK1"))
                .isEqualTo("Digest username=\"1000\", realm=\"asterisk\", nonce=\"" + NONCE + "\""
                        + ", cnonce=\"cK1\", nc=00000001, qop=auth"
                        + ", uri=\"sip:1000@127.0.0.1:5060\""
                        + ", response=\"fca231b5e073c97c0fcade3177794b16\"");
    }

    @Test
    void testAuthorizationHeaderNoQop() {
        var challenge = new SipDigest.Challenge(REALM, NONCE, null);
        String header = SipDigest.authorizationHeader(USER, PASS, REGISTER, URI, challenge, 1, "cK1");

        assertThat(header).isEqualTo("Digest username=\"1000\", realm=\"asterisk\", nonce=\"" + NONCE + "\""
                + ", uri=\"sip:1000@127.0.0.1:5060\""
                + ", response=\"d57a5638edba9d98bed4904771a5cba4\"");
        assertThat(header).doesNotContain("cnonce").doesNotContain("nc=");
    }
}
