package ssg.legoflow.interop.sip;

import org.junit.jupiter.api.*;
import ssg.legoflow.media.sip.header.SipHeaders;
import ssg.legoflow.media.sip.protocol.SipRequest;
import ssg.legoflow.media.sip.protocol.SipResponse;
import ssg.legoflow.media.sip.registration.SipDigest;
import ssg.legoflow.media.sip.registration.SipRegistrationClient;
import ssg.legoflow.media.sip.transport.UdpSipTransport;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import static org.assertj.core.api.Assertions.*;

/**
 * Interoperability test: Lego Flow SIP client ↔ real Asterisk (andrius/asterisk,
 * pjsip 2.17) over UDP.
 *
 * <p>Covers the full RFC 3261 registration sequence against the reference:
 * unauthenticated REGISTER → 401 Digest challenge → authenticated REGISTER
 * (200 OK, binding created) → authenticated unregister (expires=0, 200 OK),
 * plus the wrong-password rejection path. The reference configuration
 * ({@code docker/asterisk/pjsip.conf}) pins the expected endpoint/AOR
 * identities — see its header comments for the three Asterisk pitfalls.
 *
 * <p>Every request carries a unique branch (RFC 3261 17.1.2); re-using a
 * branch across the CSeq sequence is rejected by pjsip with
 * 400 "Retransmission with different CSeq".
 *
 * <p>Runs in the {@code interop-rest-infra} group
 * ({@code docker-compose -f docker-compose.rest-infra.yml up asterisk}).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("interop-rest-infra")
class SipInteropTest {

    /** D-38 load-tolerance scale for the await budget. */
    private static final long AWAIT_MS = 30_000;

    private final String host = System.getProperty("interop.sip.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.sip.port", "5060"));
    private final String username = System.getProperty("interop.sip.user", "1000");
    private final String password = System.getProperty("interop.sip.password", "secret1000");
    /**
     * Stable client port: the registrar keeps ONE contact slot
     * (max_contacts=1). A repeated REGISTER with the SAME Contact URI
     * replaces the binding (RFC 3261 10.2), while a new-ephemeral-port
     * contact after an interrupted run would be an ADD into a full AOR
     * and is rejected 403 until the stale binding expires (3599 s).
     */
    private final int clientPort = Integer.parseInt(System.getProperty("interop.sip.clientport", "39001"));

    private UdpSipTransport transport;
    private final ConcurrentLinkedQueue<SipResponse> responses = new ConcurrentLinkedQueue<>();

    @BeforeAll
    void setUp() throws Exception {
        // Bind the client transport to a fixed port on the host so the
        // sent-by address matches the Contact URI the registrar is told.
        transport = new UdpSipTransport(new InetSocketAddress(host, clientPort));
        transport.start((message, source) -> {
            if (message instanceof SipResponse response) {
                responses.add(response);
            }
        });
    }

    @AfterAll
    void tearDown() throws Exception {
        if (transport != null) {
            transport.close();
        }
    }

    @Test
    void testUnauthenticatedRegisterIsChallenged() throws Exception {
        var client = newClient();
        var response = sendAndAwait(client.register(3600));
        assertThat(response.statusCode())
                .as("unauthenticated REGISTER must be challenged, got: %s %s",
                        response.statusCode(), response.reasonPhrase())
                .isEqualTo(401);

        var challenge = SipDigest.parseChallenge(
                response.headers().first(SipHeaders.WWW_AUTHENTICATE).orElseThrow(
                        () -> new AssertionError("401 without WWW-Authenticate: " + response)));
        assertThat(challenge.realm()).isEqualTo("asterisk");
        assertThat(challenge.nonce()).isNotBlank();
        assertThat(challenge.qop()).isEqualTo("auth");
        assertThat(response.headers().first(SipHeaders.CALL_ID)).hasValue(client.callId());
    }

    @Test
    void testAuthenticatedRegisterFlow() throws Exception {
        var client = newClient();
        String cnonce = "c" + UUID.randomUUID().toString().substring(0, 8);

        // 1. Unauthenticated REGISTER -> 401 challenge
        var challengeResponse = sendAndAwait(client.register(3600));
        assertThat(challengeResponse.statusCode()).isEqualTo(401);
        var challenge = SipDigest.parseChallenge(
                challengeResponse.headers().first(SipHeaders.WWW_AUTHENTICATE).orElseThrow());

        // 2. Authenticated REGISTER (nc=1) -> 200 OK + binding
        var registered = withAuth(client.register(3600),
                SipDigest.authorizationHeader(username, password, "REGISTER",
                        clientUri(), challenge, 1, cnonce));
        var ok = sendAndAwait(registered);
        assertThat(ok.statusCode())
                .as("authenticated REGISTER must be accepted, got: %s %s",
                        ok.statusCode(), ok.reasonPhrase())
                .isEqualTo(200);
        assertThat(ok.headers().first(SipHeaders.CONTACT).orElse("")).contains("<" + contactUri() + ">");
        assertThat(ok.headers().expires()).contains(3600);
        assertThat(ok.headers().first(SipHeaders.SERVER).orElse("")).contains("Asterisk");
        // The registrar adds its own tag to the To header
        assertThat(ok.headers().first(SipHeaders.TO).orElse("")).contains(";tag=");

        // 3. Authenticated unregister (nc=2, expires=0) -> 200 OK
        var unregistered = withAuth(client.unregister(),
                SipDigest.authorizationHeader(username, password, "REGISTER",
                        clientUri(), challenge, 2, cnonce));
        var bye = sendAndAwait(unregistered);
        assertThat(bye.statusCode()).isEqualTo(200);
    }

    @Test
    void testWrongPasswordIsRejected() throws Exception {
        var client = newClient();
        String cnonce = "c" + UUID.randomUUID().toString().substring(0, 8);

        var challengeResponse = sendAndAwait(client.register(3600));
        assertThat(challengeResponse.statusCode()).isEqualTo(401);
        var challenge = SipDigest.parseChallenge(
                challengeResponse.headers().first(SipHeaders.WWW_AUTHENTICATE).orElseThrow());

        var badAuth = withAuth(client.register(3600),
                SipDigest.authorizationHeader(username, "wrong-password", "REGISTER",
                        clientUri(), challenge, 1, cnonce));
        var rejected = sendAndAwait(badAuth);
        assertThat(rejected.statusCode())
                .as("wrong password must not register, got: %s %s",
                        rejected.statusCode(), rejected.reasonPhrase())
                .isNotEqualTo(200);
    }

    private SipRegistrationClient newClient() {
        var local = transport.localAddress();
        String viaPrefix = "SIP/2.0/UDP " + local.getHostString() + ":" + local.getPort();
        return new SipRegistrationClient(clientUri(), aorUri(), contactUri(), viaPrefix);
    }

    /** Request URI = registrar URI = digest URI (must match the REGISTER). */
    private String clientUri() {
        return "sip:" + username + "@" + host + ":" + port;
    }

    /** AOR: the username the Asterisk endpoint/AOR sections are named after. */
    private String aorUri() {
        return "sip:" + username + "@" + host;
    }

    private String contactUri() {
        var local = transport.localAddress();
        return "sip:" + username + "@" + local.getHostString() + ":" + local.getPort();
    }

    private SipRequest withAuth(SipRequest request, String authorization) {
        var headers = new SipHeaders(request.headers().toMap());
        headers.set(SipHeaders.AUTHORIZATION, authorization);
        return new SipRequest(request.method(), request.requestUri(), headers);
    }

    /**
     * Waits for the response matching {@code sent}'s Call-ID + CSeq.
     *
     * @param sent the request just sent
     * @return the matching response
     */
    private SipResponse sendAndAwait(SipRequest request) throws Exception {
        transport.send(request, new InetSocketAddress(host, port));
        return awaitResponse(request);
    }

    private SipResponse awaitResponse(SipRequest sent) {
        var deadline = System.nanoTime() + AWAIT_MS * 1_000_000L;
        var wantCallId = sent.headers().first(SipHeaders.CALL_ID).orElse(null);
        var wantCSeq = sent.headers().first(SipHeaders.CSEQ).orElse(null);
        while (System.nanoTime() < deadline) {
            var response = responses.poll();
            if (response == null) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted awaiting SIP response", e);
                }
                continue;
            }
            var callId = response.headers().first(SipHeaders.CALL_ID).orElse(null);
            var cSeq = response.headers().first(SipHeaders.CSEQ).orElse(null);
            if (wantCallId != null && !wantCallId.equals(callId)) {
                continue; // stray response from another client
            }
            if (wantCSeq != null && !wantCSeq.equals(cSeq)) {
                continue;
            }
            return response;
        }
        throw new AssertionError("No SIP response within " + AWAIT_MS + " ms for " + sent);
    }
}
