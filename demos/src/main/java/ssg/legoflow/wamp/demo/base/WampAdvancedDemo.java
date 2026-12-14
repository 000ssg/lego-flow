package ssg.legoflow.wamp.demo.base;

import ssg.legoflow.wamp.core.WampMessage;
import ssg.legoflow.wamp.core.WampMessageType;
import ssg.legoflow.wamp.core.auth.WampCraAuth;
import ssg.legoflow.wamp.core.serialization.WampSerializerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Demonstrates the WAMP advanced-profile surface the earlier wamp demos
 * (JSON transport only) did not exercise: WAMP-CRA authentication
 * (challenge / sign / verify, RFC 5746 §9.14) and the binary serializers
 * (CBOR and MessagePack, RFC 7049 / the MessagePack spec) through
 * serialize → deserialize round trips of the AUTH messages.
 *
 * @since 0.2.0
 */
public final class WampAdvancedDemo {

    private static final Logger LOG = LoggerFactory.getLogger(WampAdvancedDemo.class);

    /** The shared secret the demo signs with. */
    static final String DEMO_SECRET = "demo-cra-secret";

    /**
     * Results from running the full demo.
     *
     * @param craChallengeGenerated        true if the generated challenge carries the auth identity
     * @param craSignatureVerified         true if the signature verifies with the correct secret
     * @param craWrongSecretRejected       true if a signature does NOT verify with the wrong secret
     * @param craChallengeMessageRoundTrip true if the CHALLENGE message survives both binary serializers
     * @param craAuthenticateMessageRoundTrip true if the AUTHENTICATE message survives both binary serializers
     * @param binarySubprotocols           the binary subprotocols the factory reports
     */
    public record Results(
            boolean craChallengeGenerated,
            boolean craSignatureVerified,
            boolean craWrongSecretRejected,
            boolean craChallengeMessageRoundTrip,
            boolean craAuthenticateMessageRoundTrip,
            int binarySubprotocols
    ) {}

    /**
     * Runs the CRA auth exchange and the binary serializer round trips.
     *
     * @return the results
     */
    public static Results runAll() {
        // WAMP-CRA: the server generates a challenge, the client signs it
        var challengeDetails = WampCraAuth.generateChallenge(42L, "alice", "user");
        String challenge = String.valueOf(challengeDetails.get("challenge"));
        boolean craChallengeGenerated = challenge.contains("\"authid\":\"alice\"")
                && challenge.contains("\"authmethod\":\"wampcra\"");

        String signature = WampCraAuth.sign(challenge, DEMO_SECRET);
        boolean craSignatureVerified = WampCraAuth.verify(challenge, DEMO_SECRET, signature);
        boolean craWrongSecretRejected = !WampCraAuth.verify(challenge, "wrong-secret", signature);

        // The AUTH wire messages survive the binary serializers
        var challengeMessage = new WampMessage.Challenge(WampCraAuth.AUTH_METHOD, challengeDetails);
        var authenticateMessage = new WampMessage.Authenticate(signature, Map.of());

        var cbor = WampSerializerFactory.createCbor();
        var messagePack = WampSerializerFactory.createMessagePack();
        // The shared binary base class is package-private in the module —
        // the demo works the two public concrete serializers through their
        // public method pairs
        var serializers = List.of(
                new RoundTrip(cbor::serialize, cbor::deserialize),
                new RoundTrip(messagePack::serialize, messagePack::deserialize));

        boolean challengeRoundTrip = true;
        boolean authenticateRoundTrip = true;
        for (var rt : serializers) {
            var decodedChallenge = rt.roundTrip(challengeMessage);
            challengeRoundTrip &= decodedChallenge.type() == WampMessageType.CHALLENGE
                    && decodedChallenge instanceof WampMessage.Challenge c
                    && WampCraAuth.AUTH_METHOD.equals(c.authMethod())
                    && challenge.equals(String.valueOf(c.extra().get("challenge")));

            var decodedAuth = rt.roundTrip(authenticateMessage);
            authenticateRoundTrip &= decodedAuth.type() == WampMessageType.AUTHENTICATE
                    && decodedAuth instanceof WampMessage.Authenticate a
                    && signature.equals(a.signature());
        }

        int binarySubprotocols = 0;
        for (var subprotocol : WampSerializerFactory.supportedSubprotocols()) {
            if (WampSerializerFactory.isBinarySubprotocol(subprotocol)) {
                binarySubprotocols++;
            }
        }

        LOG.info("WAMP advanced demo: challenge={} sign={} wrongRejected={} "
                        + "challengeRT={} authRT={} binarySubprotocols={}",
                craChallengeGenerated, craSignatureVerified, craWrongSecretRejected,
                challengeRoundTrip, authenticateRoundTrip, binarySubprotocols);

        return new Results(
                craChallengeGenerated,
                craSignatureVerified,
                craWrongSecretRejected,
                challengeRoundTrip,
                authenticateRoundTrip,
                binarySubprotocols);
    }

    /** A serialize/deserialize pair over the public concrete serializers. */
    private record RoundTrip(Function<WampMessage, byte[]> serialize,
                             Function<byte[], WampMessage> deserialize) {
        WampMessage roundTrip(WampMessage message) {
            return deserialize.apply(serialize.apply(message));
        }
    }

    /**
     * Runs the demo and prints the results.
     *
     * @param args unused
     */
    public static void main(String[] args) {
        var results = runAll();
        System.out.println("WAMP Advanced Demo Results");
        System.out.println("  CRA challenge generated : " + results.craChallengeGenerated());
        System.out.println("  CRA signature verified  : " + results.craSignatureVerified());
        System.out.println("  CRA wrong secret rejected: " + results.craWrongSecretRejected());
        System.out.println("  CHALLENGE round trips   : " + results.craChallengeMessageRoundTrip());
        System.out.println("  AUTHENTICATE round trips: " + results.craAuthenticateMessageRoundTrip());
        System.out.println("  binary subprotocols     : " + results.binarySubprotocols());
    }
}
