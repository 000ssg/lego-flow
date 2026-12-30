package ssg.legoflow.network.snmp.client;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.*;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Core-level pin of the USM request/response security loop (RFC 3414
 * §4.4 + §5.3) — the bytes a manager and agent must exchange for
 * authNoPriv/authPriv to interoperate:
 *
 * <ol>
 *   <li>manager: {@link SnmpMessageExchange#finalizeRequest} — privacy
 *       first (ciphertext becomes the data field), then the digest over
 *       the zeroed-auth placeholder;</li>
 *   <li>agent: verify the digest over the canonical (zeroed-auth)
 *       re-encode, decrypt the scoped data;</li>
 *   <li>agent: build, encrypt and sign the response;</li>
 *   <li>manager: {@link SnmpMessageExchange#decodeSecureResponse} —
 *       verify, then decrypt.</li>
 * </ol>
 *
 * <p>Both "sides" share the localized keys derived from one passphrase +
 * the AGENT's engine ID — exactly the state a real pair reaches after
 * engine discovery (RFC 3414 §4).
 */
class SnmpMessageExchangeSecurityTest {

    // The authoritative (agent) engine ID — both sides localize with it.
    private static final byte[] AGENT_ENGINE_ID =
            {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C};
    private static final int AGENT_BOOTS = 3;
    private static final int AGENT_TIME = 77;

    private final UsmEngine managerEngine = new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C});
    private final UsmEngine agentEngine = new UsmEngine(AGENT_ENGINE_ID, AGENT_BOOTS);

    private UsmUser user(AuthProtocol auth, PrivProtocol priv) {
        byte[] authKey = auth == AuthProtocol.NONE ? new byte[0]
                : UsmKeyUtils.deriveLocalizedKey("authpass", AGENT_ENGINE_ID, auth);
        // RFC 3414: the privacy key is derived with the same hash as auth.
        byte[] privKey = priv == PrivProtocol.NONE ? new byte[0]
                : UsmKeyUtils.deriveLocalizedKey("privpass", AGENT_ENGINE_ID, auth);
        return new UsmUser("interop", auth, authKey, priv, privKey);
    }

    private SnmpPdu.GetRequest sampleGet() {
        return new SnmpPdu.GetRequest(7, 0, 0,
                VarBindList.of(VarBind.ofNull("1.3.6.1.2.1.1.1.0")));
    }

    // ── Request direction ──

    @Test
    void testAuthNoPrivRequestIsSigned() {
        UsmUser user = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.NONE);
        SnmpMessage request = SnmpMessageExchange.buildRequest(100,
                SecurityLevel.AUTH_NO_PRIV, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME,
                user, sampleGet());
        byte[] wire = SnmpMessageExchange.finalizeRequest(
                request, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME, user, managerEngine);

        SnmpMessage decoded = SnmpCodec.decodeMessage(wire);
        UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(decoded.securityParams());
        assertThat(usm.userName()).isEqualTo("interop");
        assertThat(usm.engineId()).isEqualTo(AGENT_ENGINE_ID);
        assertThat(usm.authParams()).hasSize(12); // signed
        assertThat(usm.authParams()).isNotEqualTo(new byte[12]); // not the placeholder
        assertThat(usm.privParams()).isEmpty();
        assertThat(decoded.scopedPdu().isEncrypted()).isFalse();

        // The agent verifies the digest over the canonical zeroed-auth
        // re-encode (the same reconstruction the manager makes in
        // decodeSecureResponse).
        SnmpMessage canonical = zeroAuthReencode(decoded, usm, user);
        assertThat(agentEngine.verifyAuth(
                SnmpCodec.encodeMessage(canonical), usm.authParams(), user)).isTrue();
    }

    @Test
    void testAuthPrivRequestIsEncryptedAndSigned() throws IOException {
        UsmUser user = user(AuthProtocol.HMAC_MD5_96, PrivProtocol.AES_128_CFB);
        SnmpMessage request = SnmpMessageExchange.buildRequest(101,
                SecurityLevel.AUTH_PRIV, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME,
                user, sampleGet());
        byte[] wire = SnmpMessageExchange.finalizeRequest(
                request, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME, user, managerEngine);

        SnmpMessage decoded = SnmpCodec.decodeMessage(wire);
        UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(decoded.securityParams());
        assertThat(usm.privParams()).hasSize(8); // AES salt
        assertThat(decoded.scopedPdu().isEncrypted()).isTrue();
        assertThat(decoded.scopedPdu().pdu()).isNull();

        // The agent decrypts and recovers the exact request PDU.
        byte[] decrypted = agentEngine.decrypt(decoded.scopedPdu().encryptedData(), user,
                usm.privParams(), usm.engineBoots(), usm.engineTime());
        SnmpPdu recovered = SnmpCodec.decodeScopedPduBytes(decrypted).pdu();
        assertThat(recovered).isEqualTo(sampleGet());
    }

    @Test
    void testAuthPrivTamperedDataFailsVerification() {
        UsmUser user = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.AES_128_CFB);
        SnmpMessage request = SnmpMessageExchange.buildRequest(102,
                SecurityLevel.AUTH_PRIV, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME,
                user, sampleGet());
        byte[] wire = SnmpMessageExchange.finalizeRequest(
                request, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME, user, managerEngine);
        wire[wire.length - 1] ^= 0x01; // corrupt the last ciphertext byte

        SnmpMessage decoded = SnmpCodec.decodeMessage(wire);
        UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(decoded.securityParams());
        SnmpMessage canonical = zeroAuthReencode(decoded, usm, user);
        assertThat(agentEngine.verifyAuth(
                SnmpCodec.encodeMessage(canonical), usm.authParams(), user)).isFalse();
    }

    // ── Response direction ──

    @Test
    void testAuthPrivResponseRoundTrip() throws IOException {
        UsmUser managerUser = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.AES_128_CFB);
        UsmUser agentUser = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.AES_128_CFB);

        SnmpPdu.Response responsePdu = new SnmpPdu.Response(7, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.OctetString.of("pong"))));
        byte[] responseWire = agentBuildsSignedEncryptedResponse(responsePdu, agentUser);

        SnmpPdu.Response decoded = SnmpMessageExchange.decodeSecureResponse(
                responseWire, managerUser, managerEngine);
        assertThat(decoded).isEqualTo(responsePdu);
    }

    @Test
    void testResponseWithBadDigestIsRejected() throws IOException {
        UsmUser managerUser = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.NONE);
        UsmUser agentUser = user(AuthProtocol.HMAC_SHA_96, PrivProtocol.NONE);

        SnmpPdu.Response responsePdu = new SnmpPdu.Response(8, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.OctetString.of("pong"))));
        byte[] responseWire = agentBuildsSignedEncryptedResponse(responsePdu, agentUser);
        // Corrupt inside the "pong" octet string (outside the digest field,
        // away from length octets) — the digest check must catch it.
        responseWire[responseWire.length - 2] ^= 0x01;

        assertThatThrownBy(() -> SnmpMessageExchange.decodeSecureResponse(
                responseWire, managerUser, managerEngine))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("authentication");
    }

    @Test
    void testNoAuthNoPrivRequestCarriesEmptyAuthParams() {
        UsmUser user = UsmUser.noAuth("probe");
        SnmpMessage request = SnmpMessageExchange.buildRequest(103,
                SecurityLevel.NO_AUTH_NO_PRIV, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME,
                user, sampleGet());
        byte[] wire = SnmpMessageExchange.finalizeRequest(
                request, AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME, user, managerEngine);

        UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(
                SnmpCodec.decodeMessage(wire).securityParams());
        // RFC 3414: empty authParams at noAuthNoPriv — the 12-zero
        // placeholder would be a protocol error to a real agent.
        assertThat(usm.authParams()).isEmpty();
        assertThat(usm.privParams()).isEmpty();
        assertThat(usm.userName()).isEqualTo("probe");
    }

    /** Plays the agent's response side: encrypt, sign, substitute. */
    private byte[] agentBuildsSignedEncryptedResponse(SnmpPdu.Response pdu, UsmUser user) {
        ScopedPdu scoped = new ScopedPdu(AGENT_ENGINE_ID, "", pdu);
        byte[] privParams = new byte[0];
        if (user.privProtocol() != PrivProtocol.NONE) {
            // RFC 3826: the IV must use the authoritative engine's
            // boots/time — the exact pair this response's USM carries.
            var enc = agentEngine.encrypt(SnmpCodec.encodeScopedPduBytes(scoped),
                    user, AGENT_BOOTS, AGENT_TIME);
            privParams = enc.privParams();
            scoped = ScopedPdu.encrypted(AGENT_ENGINE_ID, "", enc.encryptedData());
        }
        byte[] placeholder = user.authProtocol() != AuthProtocol.NONE
                ? new byte[12] : new byte[0];
        SnmpMessage toSign = agentMessage(user, placeholder, privParams, scoped);
        byte[] digest = user.authProtocol() != AuthProtocol.NONE
                ? agentEngine.computeAuth(SnmpCodec.encodeMessage(toSign), user)
                : new byte[0];
        return SnmpCodec.encodeMessage(agentMessage(user, digest, privParams, scoped));
    }

    private SnmpMessage agentMessage(UsmUser user, byte[] authParams, byte[] privParams,
                                     ScopedPdu scoped) {
        return SnmpMessage.builder()
                .msgId(1)
                .msgMaxSize(SnmpMessageExchange.DEFAULT_MAX_SIZE)
                .securityLevel(user.privProtocol() != PrivProtocol.NONE
                        ? SecurityLevel.AUTH_PRIV : SecurityLevel.AUTH_NO_PRIV)
                .securityParams(SnmpCodec.encodeUsmSecurityParams(
                        new UsmSecurityParameters(AGENT_ENGINE_ID, AGENT_BOOTS, AGENT_TIME,
                                user.userName(), authParams, privParams)))
                .scopedPdu(scoped)
                .build();
    }

    /** The canonical zeroed-auth re-encode (the form the digest covers). */
    private SnmpMessage zeroAuthReencode(SnmpMessage msg, UsmSecurityParameters usm,
                                         UsmUser user) {
        return SnmpMessage.builder()
                .msgVersion(msg.msgVersion())
                .msgId(msg.msgId())
                .msgMaxSize(msg.msgMaxSize())
                .msgFlags(msg.msgFlags())
                .msgSecurityModel(SnmpMessage.SECURITY_MODEL_USM)
                .securityParams(SnmpCodec.encodeUsmSecurityParams(
                        new UsmSecurityParameters(usm.engineId(), usm.engineBoots(),
                                usm.engineTime(), user.userName(), new byte[12],
                                usm.privParams())))
                .scopedPdu(msg.scopedPdu())
                .build();
    }
}
