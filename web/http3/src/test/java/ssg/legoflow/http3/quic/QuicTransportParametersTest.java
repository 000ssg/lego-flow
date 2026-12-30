package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Golden pins for the transport-parameter wire codec (RFC 9000 §18).
 *
 * <p>The expected byte strings are hand-derived from the pinned spec
 * text — §16 varint pseudocode (cross-checked against its printed
 * examples 0x7bbd→15293 and 0x9d7f3e7d→494,878,333) and the §18.2 /
 * Table 6 registry — plus the RFC 9368 version_information layout,
 * independently of the encoder/decoder under test (Wire Format
 * Golden-Pin Discipline: a same-codebase round trip is never the
 * proof). This class also pins the C6b regression: the client
 * MUST-NOT check was keyed on a fabricated parameter id (0x11 under
 * the name STATELESS_RESET_TOKEN_CLIENT), which is actually
 * version_information (RFC 9368) — advertised unconditionally by real
 * clients such as aioquic and caddy/go-quic, so the lego server role
 * closed every real client at the first flight. Zero unit tests
 * existed for this codec before C6b.</p>
 */
class QuicTransportParametersTest {

    /**
     * A client's parameters as a modern client sends them:
     * max_idle_timeout (0x01) = 30000, initial_source_connection_id
     * (0x0f) = 8 bytes, and version_information (0x11, RFC 9368) =
     * chosen 0x00000001 + available [0x00000001] (8 bytes).
     */
    private static final byte[] CLIENT_PARAMS_WITH_VERSION_INFORMATION =
            hex("010480007530" + "0f08aabbccddeeff0011" + "11080000000100000001");

    /** Single-tuple byte strings, one per server-only parameter. */
    private static final byte[] ORIGINAL_DESTINATION_CID =
            hex("00080102030405060708");
    private static final byte[] STATELESS_RESET_TOKEN =
            hex("0210000102030405060708090a0b0c0d0e0f");
    private static final byte[] PREFERRED_ADDRESS =
            hex("0d04deadbeef");
    private static final byte[] RETRY_SOURCE_CID =
            hex("10080a0b0c0d0e0f1011");

    /**
     * A server's parameters with all default settings (no connection
     * IDs, no stateless reset token), per the Table 6 registry order:
     * 0x01 max_idle_timeout=30000, 0x03 max_udp_payload_size=1200,
     * 0x04 initial_max_data=1048576, 0x05/0x06/0x07 stream data
     * =262144 each, 0x08/0x09 stream limits=100 each (0x09 is sent in
     * BOTH roles — RFC 9000 §18.2: an absent initial_max_streams_uni
     * means the peer cannot open ANY uni stream, which for HTTP/3
     * deadlocks the peer's control stream), 0x0a ack_delay_exponent=3,
     * 0x0b max_ack_delay=25, 0x0e active_connection_id_limit=2.
     */
    private static final byte[] SERVER_PARAMS_GOLDEN = hex(
            "010480007530" +
            "030244b0" +
            "040480100000" +
            "050480040000" +
            "060480040000" +
            "070480040000" +
            "08024064" +
            "09024064" +
            "0a0103" +
            "0b0119" +
            "0e0102");

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    @Test
    void clientParametersWithVersionInformationPassValidation() {
        QuicTransportParameters.Decoded dec =
                QuicTransportParameters.decode(CLIENT_PARAMS_WITH_VERSION_INFORMATION);
        assertThat(dec.maxIdleTimeoutMs()).isEqualTo(30_000);
        assertThat(dec.initialScid()).isEqualTo(hex("aabbccddeeff0011"));
        // the extension parameter is parsed and carried in raw, to be ignored
        assertThat(dec.raw()).containsKey(0x11);
        assertThat(dec.raw().get(0x11)).isEqualTo(hex("0000000100000001"));
        assertThatCode(() -> QuicTransportParameters.Decoded.checkNotServerOnly(dec))
                .doesNotThrowAnyException();
    }

    @Test
    void eachServerOnlyClientParameterIsRejectedWithTransportParameterError() {
        for (byte[] wire : new byte[][]{
                ORIGINAL_DESTINATION_CID, STATELESS_RESET_TOKEN, PREFERRED_ADDRESS, RETRY_SOURCE_CID}) {
            assertThatThrownBy(() -> QuicTransportParameters.Decoded.checkNotServerOnly(
                    QuicTransportParameters.decode(wire)))
                    .isInstanceOfSatisfying(QuicTlsException.class, e ->
                            assertThat(e.quicErrorCode())
                                    .isEqualTo(QuicErrorCode.TRANSPORT_PARAMETER_ERROR.code()));
        }
    }

    @Test
    void serverParametersEncodeToThePinnedRegistryByteString() {
        byte[] encoded = QuicTransportParameters.encode(new QuicSettings(), true, null, null, null);
        assertThat(encoded).isEqualTo(SERVER_PARAMS_GOLDEN);
        // and the decode round trip reads the pinned values back
        QuicTransportParameters.Decoded dec = QuicTransportParameters.decode(encoded);
        assertThat(dec.maxIdleTimeoutMs()).isEqualTo(30_000);
        assertThat(dec.maxUdpPayloadSize()).isEqualTo(1200);
        assertThat(dec.initialMaxData()).isEqualTo(1_048_576);
        assertThat(dec.initialMaxStreamsUni()).isEqualTo(100);
        assertThat(dec.activeConnectionIdLimit()).isEqualTo(2);
    }

    /**
     * C6b regression: the client role MUST include
     * initial_max_streams_uni (0x09) with a non-zero value. RFC 9000
     * §18.2: "If this parameter is absent or zero, the peer cannot open
     * unidirectional streams until a MAX_STREAMS frame is sent." For
     * HTTP/3 the peer's control stream (RFC 9114 §4.1) is a uni stream,
     * and go-quic (caddy) opens it in newRawServerConn BEFORE the
     * request-stream accept loop — a client that omits the parameter
     * makes the peer's request handling block forever (the silent C6b
     * stall: every packet ACKed, nothing dispatched). The client's
     * default-settings encoding is byte-identical to the server's
     * (with no connection IDs / reset token): same core limits.
     */
    @Test
    void clientParametersIncludeInitialMaxStreamsUni() {
        byte[] encoded = QuicTransportParameters.encode(new QuicSettings(), false, null, null, null);
        assertThat(encoded).isEqualTo(SERVER_PARAMS_GOLDEN);
        QuicTransportParameters.Decoded dec = QuicTransportParameters.decode(encoded);
        assertThat(dec.initialMaxStreamsUni()).isEqualTo(100);
        assertThat(dec.raw().keySet()).contains(QuicTransportParameters.INITIAL_MAX_STREAMS_UNI);
        // ...and still no server-only ids
        assertThat(dec.raw().keySet()).doesNotContain(
                QuicTransportParameters.ORIGINAL_DESTINATION_CONNECTION_ID,
                QuicTransportParameters.RETRY_SOURCE_CONNECTION_ID);
    }

    /**
     * The decode side of the same rule: an ABSENT initial_max_streams_uni
     * means 0 ("absent or zero" — RFC 9000 §18.2), not "unlimited" — the
     * peer of a parameter-less sender cannot open uni streams until a
     * MAX_STREAMS frame raises the limit.
     */
    @Test
    void absentInitialMaxStreamsUniDecodesToZeroPerSpec() {
        byte[] params = hex("010480007530"); // max_idle_timeout=30000 only
        assertThat(QuicTransportParameters.decode(params).initialMaxStreamsUni()).isZero();
    }

    @Test
    void clientParametersOmitTheServerOnlyIds() {
        byte[] encoded = QuicTransportParameters.encode(new QuicSettings(), false, null, null, null);
        QuicTransportParameters.Decoded dec = QuicTransportParameters.decode(encoded);
        assertThat(dec.raw().keySet())
                .doesNotContain(
                        QuicTransportParameters.ORIGINAL_DESTINATION_CONNECTION_ID,
                        QuicTransportParameters.STATELESS_RESET_TOKEN,
                        QuicTransportParameters.PREFERRED_ADDRESS,
                        QuicTransportParameters.RETRY_SOURCE_CONNECTION_ID);
        // the client still sends its core limits
        assertThat(dec.raw().keySet())
                .contains(
                        QuicTransportParameters.MAX_IDLE_TIMEOUT,
                        QuicTransportParameters.INITIAL_MAX_DATA,
                        QuicTransportParameters.ACTIVE_CONNECTION_ID_LIMIT);
    }
}
