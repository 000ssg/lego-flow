package ssg.legoflow.http.auth.spnego;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import ssg.legoflow.auth.gssapi.GssConfig;
import ssg.legoflow.http.auth.AuthContext;
import ssg.legoflow.http.auth.AuthResult;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpMethod;
/**
 * Coverage tests for the remaining branches in NegotiateAuthScheme.
 */
class NegotiateAuthSchemeCoverageTest {

    private static SpnegoConfig makeConfig() {
        return SpnegoConfig.builder()
                .gssConfig(GssConfig.builder()
                        .realm("EXAMPLE.COM")
                        .kdc("kdc.example.com")
                        .servicePrincipal("HTTP/server@example.com")
                        .build())
                .build();
    }

    @Test void testAuthenticateInvalidBase64Token() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        // Invalid base64 data that will trigger decode failure
        request.getHeaders().set("Authorization", "Negotiate invalid!base64@#");
        
        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOf(AuthResult.Failure.class);
    }

    @Test void testAuthenticateWithStripRealmTrue() {
        var config = SpnegoConfig.builder()
                .gssConfig(GssConfig.builder()
                        .realm("EXAMPLE.COM")
                        .kdc("kdc.example.com")
                        .servicePrincipal("HTTP/server@example.com")
                        .build())
                .stripRealmFromPrincipal(true)
                .build();
        var scheme = new NegotiateAuthScheme(config);
        
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        String token = java.util.Base64.getEncoder().encodeToString("token".getBytes());
        request.getHeaders().set("Authorization", "Negotiate " + token);
        
        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOfAny(AuthResult.Challenge.class, AuthResult.Failure.class);
    }

    @Test void testAuthenticateWithJustSpacesToken() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        request.getHeaders().set("Authorization", "Negotiate   ");
        
        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOf(AuthResult.Challenge.class);
    }

    @Test void testExtractCredentialsWithEmptyToken() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        request.getHeaders().set("Authorization", "Negotiate  ");
        
        var creds = scheme.extractCredentials(request);
        assertThat(creds).isInstanceOf(ssg.legoflow.http.auth.AuthCredentials.None.class);
    }

    @Test void testExtractCredentialsWithWhitespaceOnlyToken() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        request.getHeaders().set("Authorization", "Negotiate\t  \t");
        
        var creds = scheme.extractCredentials(request);
        assertThat(creds).isInstanceOf(ssg.legoflow.http.auth.AuthCredentials.None.class);
    }

    @Test void testExtractCredentialsWithValidToken() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        String token = java.util.Base64.getEncoder().encodeToString("mytoken".getBytes());
        request.getHeaders().set("Authorization", "Negotiate " + token);
        
        var creds = scheme.extractCredentials(request);
        assertThat(creds).isInstanceOf(ssg.legoflow.http.auth.AuthCredentials.Bearer.class);
    }

    @Test void testAuthenticateMixedCasePrefix() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        String token = java.util.Base64.getEncoder().encodeToString("token".getBytes());
        request.getHeaders().set("Authorization", "nEGotIaTe " + token);
        
        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOfAny(AuthResult.Challenge.class, AuthResult.Failure.class);
    }

    @Test void testAuthenticateWithGssUnavailableReturnsChallengeOrFailure() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        String token = java.util.Base64.getEncoder().encodeToString("somegssdata".getBytes());
        request.getHeaders().set("Authorization", "Negotiate " + token);
        
        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOfAny(AuthResult.Challenge.class, AuthResult.Failure.class);
    }

    @Test void testSpnegoConfigStripRealmExplicitFalse() {
        var config = SpnegoConfig.builder().gssConfig(
                GssConfig.builder().realm("EXAMPLE.COM")
                        .kdc("kdc.example.com")
                        .servicePrincipal("HTTP/server@example.com").build())
                .stripRealmFromPrincipal(false)
                .build();
        assertThat(config.stripRealmFromPrincipal()).isFalse();
    }

    @Test void testNullAuthHeaderReturnsChallenge() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        // No Authorization header at all

        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOf(AuthResult.Challenge.class);
    }

    /**
     * A well-formed SPNEGO NegTokenInit (per RFC 4178, built by the shared
     * SpnegoTokenHandler) exercises the wrapper-extraction branch: the inner
     * mechanism token is extracted, then GSS processing is attempted.
     * Without a KDC the exchange cannot complete, so the outcome is a
     * failure (GSS unavailable / bad token) or a challenge — never success.
     */
    @Test void testAuthenticateSpnegoWrapperExtractsMechToken() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        byte[] spnegoToken = ssg.legoflow.auth.gssapi.SpnegoTokenHandler
                .createNegTokenInit("kerberos-ap-req".getBytes());
        request.getHeaders().set("Authorization",
                "Negotiate " + java.util.Base64.getEncoder().encodeToString(spnegoToken));

        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOfAny(AuthResult.Challenge.class, AuthResult.Failure.class);
    }

    /**
     * A token that passes the SPNEGO sniff (0x60 wrapper + SPNEGO OID +
     * NegTokenInit tag) but whose sequence carries no mechToken [2] field
     * makes extractMechToken throw — the invalid-format failure branch.
     * Fully deterministic: no GSS call is reached.
     */
    @Test void testAuthenticateBrokenSpnegoTokenFailsExtraction() {
        var scheme = new NegotiateAuthScheme(makeConfig());
        var request = HttpRequest.of(HttpMethod.GET, "/path");
        byte[] broken = new byte[] {
                0x60, 0x0e,                                             // APPLICATION [0], len 14
                0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02,         // SPNEGO OID 1.3.6.1.5.5.2
                (byte) 0xa0, 0x06,                                      // NegTokenInit [0], len 6
                0x30, 0x04,                                             // SEQUENCE len 4
                0x04, 0x02, 0x01, 0x00                                  // OCTET STRING — no mechToken [2]
        };
        request.getHeaders().set("Authorization",
                "Negotiate " + java.util.Base64.getEncoder().encodeToString(broken));

        var result = scheme.authenticate(request, AuthContext.ofRealm("test.realm"));
        assertThat(result).isInstanceOf(AuthResult.Failure.class);
        assertThat(((AuthResult.Failure) result).reason()).isEqualTo("Invalid SPNEGO token format");
    }

    /**
     * The pure realm-stripping contract of the success path — both arms
     * (with realm, without) — pinned deterministically; the production
     * caller (the KDC-bound success branch of authenticate) is out of unit
     * scope by module policy.
     */
    @Test void testStripRealmBothArms() {
        assertThat(NegotiateAuthScheme.stripRealm("user@EXAMPLE.COM")).isEqualTo("user");
        assertThat(NegotiateAuthScheme.stripRealm("user")).isEqualTo("user");
        assertThat(NegotiateAuthScheme.stripRealm("@EXAMPLE.COM")).isEqualTo("@EXAMPLE.COM");
    }
}
