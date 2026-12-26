package ssg.legoflow.http.demo;

import ssg.legoflow.http.demo.multi.AuthenticatedClientServerDemo;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the socket-based client/server/auth/proxy demo end to end and
 * asserts every scenario behaved per spec.
 *
 * @since 0.3.0
 */
class AuthenticatedClientServerDemoTest {

    @Test
    void testAllScenarios() throws Exception {
        var results = AuthenticatedClientServerDemo.runAll();

        assertThat(results.unauthenticatedChallenge())
                .as("unauthenticated request gets the 401 Basic challenge")
                .isTrue();
        assertThat(results.authenticatedRoundTrip())
                .as("authenticated request receives the protected body")
                .isTrue();
        assertThat(results.wrongCredentialsRejected())
                .as("wrong password is rejected")
                .isTrue();
        assertThat(results.excludedPathBypass())
                .as("the excluded path bypasses auth")
                .isTrue();
        assertThat(results.proxyChallenge())
                .as("missing proxy credentials get the 407 challenge")
                .isTrue();
        assertThat(results.proxyThenOriginChallenge())
                .as("proxy-passed request without origin credentials gets the origin 401")
                .isTrue();
        assertThat(results.fullChainAuthenticated())
                .as("proxy + origin credentials complete the chain")
                .isTrue();
    }
}
