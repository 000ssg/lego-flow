package ssg.legoflow.xmpp.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Base64;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link SaslAuthenticator}.
 *
 * <p>The {@code ...Stub...} methods pin the STUB explicitly (see the
 * class javadoc): the {@code authenticate*} methods SIMULATE success —
 * no {@code <auth>} element is sent, no server response is awaited.
 * The names say that; an assertion here that reads as "authentication
 * works" would launder the stub. The real-exchange path (send
 * {@code <auth>}, await {@code <success>}/{@code <failure>}) is
 * pending — when it lands, these pins are replaced by real-path tests
 * (a self-started server or the prosody interop login).
 *
 * <p>{@code testGeneratePlainAuth} and {@code testGenerateAuthXml} pin
 * the REAL parts of the class (the RFC 6120 §7.2 encoding and the
 * {@code <auth>} element).
 *
 * @since 0.1.0
 */
class SaslAuthenticatorTest {

    private SaslAuthenticator authenticator;

    @BeforeEach
    void setUp() {
        authenticator = new SaslAuthenticator();
    }

    /**
     * Pins the STUB: PLAIN "authentication" returns true WITHOUT any
     * exchange — no bytes leave the client. Renamed per the stub
     * discipline so the test cannot be read as verifying real auth.
     */
    @Test
    void testPlainAuthenticationStubSimulatesSuccess() {
        boolean result = authenticator.authenticate(SaslMechanism.PLAIN, "user", "pass").join();
        assertThat(result).isTrue();
        assertThat(authenticator.isAuthenticated()).isTrue();
        assertThat(authenticator.getUsername()).isEqualTo("user");
    }

    /** Real part: the RFC 6120 §7.2 PLAIN encoding (authzid NUL authcid NUL passwd, base64). */
    @Test
    void testGeneratePlainAuth() {
        String encoded = authenticator.generatePlainAuth("user", "pass");
        byte[] decoded = Base64.getDecoder().decode(encoded);
        String plain = new String(decoded);
        assertThat(plain).isEqualTo("\0user\0pass");
    }

    /**
     * Pins the STUB: SCRAM "authentication" returns true without the
     * RFC 5802/7677 challenge-response flow (no nonce, no Hi, no
     * signature) — the exchange does not exist yet.
     */
    @Test
    void testScramAuthenticationStubSimulatesSuccess() {
        boolean result = authenticator.authenticate(SaslMechanism.SCRAM_SHA_1, "user", "pass").join();
        assertThat(result).isTrue();
        assertThat(authenticator.getCurrentMechanism()).isEqualTo(SaslMechanism.SCRAM_SHA_1);
    }

    /**
     * Pins the STUB: {@code processChallenge} returns a fabricated
     * placeholder ("response-step-N"), NOT a real SCRAM response.
     */
    @Test
    void testProcessChallengeStubReturnsPlaceholder() {
        authenticator.authenticate(SaslMechanism.SCRAM_SHA_1, "user", "pass").join();
        String response = authenticator.processChallenge("c2VydmVyLWNoYWxsZW5nZQ==");
        assertThat(response).isNotEmpty();
        // The placeholder shape — documented in the STUB javadoc.
        assertThat(new String(Base64.getDecoder().decode(response), java.nio.charset.StandardCharsets.UTF_8))
                .startsWith("response-step-");
    }

    /** Real part: the {@code <auth>} element generation. */
    @Test
    void testGenerateAuthXml() {
        String xml = authenticator.generateAuthXml(SaslMechanism.PLAIN, "user", "pass");
        assertThat(xml).contains("mechanism='PLAIN'");
        assertThat(xml).contains("xmlns='urn:ietf:params:xml:ns:xmpp-sasl'");
    }

    /**
     * Pins the STUB: ANONYMOUS "authentication" returns true without
     * any exchange.
     */
    @Test
    void testAnonymousAuthenticationStubSimulatesSuccess() {
        boolean result = authenticator.authenticate(SaslMechanism.ANONYMOUS, "ignored", "ignored").join();
        assertThat(result).isTrue();
        assertThat(authenticator.getUsername()).isEqualTo("anonymous");
    }
}
