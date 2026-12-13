package ssg.legoflow.wamp.demo.base;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link WampAdvancedDemo} and verifies the WAMP advanced-profile
 * surface: WAMP-CRA challenge/sign/verify (correct secret verifies, a
 * wrong secret does not) and the binary serializer round trips of the
 * CHALLENGE and AUTHENTICATE messages over CBOR and MessagePack.
 *
 * @since 0.2.0
 */
@Timeout(120)
class WampAdvancedDemoTest {

    @Test
    void testAllFeatures() {
        // Given: a demo running the WAMP-CRA exchange and binary round trips
        var results = WampAdvancedDemo.runAll();

        // Then: the CRA challenge carries the auth identity and method
        assertThat(results.craChallengeGenerated())
                .as("the challenge must carry authid + wampcra")
                .isTrue();

        // Then: the signature verifies with the right secret and not the wrong one
        assertThat(results.craSignatureVerified())
                .isTrue();
        assertThat(results.craWrongSecretRejected())
                .as("a signature must not verify with the wrong secret")
                .isTrue();

        // Then: the AUTH messages survive both binary serializers
        assertThat(results.craChallengeMessageRoundTrip())
                .as("CHALLENGE must round-trip through CBOR and MessagePack")
                .isTrue();
        assertThat(results.craAuthenticateMessageRoundTrip())
                .as("AUTHENTICATE must round-trip through CBOR and MessagePack")
                .isTrue();

        // Then: the factory reports the two binary subprotocols
        assertThat(results.binarySubprotocols())
                .as("wamp.2.cbor + wamp.2.msgpack")
                .isEqualTo(2);
    }
}
