package ssg.legoflow.network.snmp.client;

import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.AuthProtocol;
import ssg.legoflow.network.snmp.security.PrivProtocol;
import ssg.legoflow.network.snmp.security.UsmEngine;
import ssg.legoflow.network.snmp.security.UsmUser;
import java.io.IOException;
/**
 * Transport-agnostic SNMP manager message core (enforce_dpdf Phase 6).
 *
 * <p>Builds the SNMPv3 request envelope around a PDU (message ID, security
 * level, remote-engine timing, USM security parameters) and validates an
 * encoded response into a {@link SnmpPdu.Response}. Both transport branches
 * share these helpers: the direct-socket {@link SnmpManager} and the
 * DP/DF/service branch ({@code SnmpManagerService}) differ only in how the
 * encoded datagrams cross the wire (blocking {@code DatagramSocket}
 * send/receive vs manager-driven {@code UdpDataChannel} datagram events) —
 * one core, two branches (WIP.md Phase 6, PLAN.md §5 step 2).
 *
 * <p>All methods are static and stateless — thread-safe.
 *
 * @since 0.3.0
 */
public final class SnmpMessageExchange {

    /** Maximum SNMP message size (RFC 3412). */
    public static final int DEFAULT_MAX_SIZE = 65507;

    private SnmpMessageExchange() {
    }

    /**
     * Builds the USM security parameters for a request.
     *
     * @param remoteEngineId the remote engine ID (may be null → empty)
     * @param engineBoots    the remote engine boots
     * @param engineTime     the remote engine time
     * @param user           the USM user (may be null → empty parameters)
     * @return the encoded security parameters
     */
    public static byte[] buildSecurityParams(byte[] remoteEngineId, int engineBoots,
                                             int engineTime, UsmUser user) {
        if (user == null) {
            return SnmpCodec.encodeUsmSecurityParams(UsmSecurityParameters.empty());
        }
        // RFC 3414: authParams is the 12-byte zero placeholder ONLY when an
        // authentication protocol is in effect (it is substituted by the
        // digest in finalizeRequest); for noAuthNoPriv it is EMPTY.
        // net-snmp rejects the 12-zero placeholder at noAuthNoPriv.
        UsmSecurityParameters params = new UsmSecurityParameters(
                remoteEngineId != null ? remoteEngineId : new byte[0],
                engineBoots,
                engineTime,
                user.userName(),
                user.authProtocol() != AuthProtocol.NONE ? new byte[12] : new byte[0],
                new byte[0]
        );
        return SnmpCodec.encodeUsmSecurityParams(params);
    }

    /**
     * Applies USM request security to a built request (RFC 3414) and
     * returns the final wire bytes.
     *
     * <p>Ordering per the spec: privacy FIRST (§5.3) — the scoped data is
     * encrypted with the origin engine's salt and the ciphertext becomes
     * the data field — then authentication (§4.4.2): the digest is
     * computed over the complete message with the 12-byte zero
     * authParams placeholder, then substituted. A noAuthNoPriv request
     * (or a null user) is encoded as built.
     *
     * @param request        the request message from {@link #buildRequest}
     * @param remoteEngineId the authoritative (remote) engine ID
     * @param engineBoots    the remote engine boots
     * @param engineTime     the remote engine time
     * @param user           the USM user (its localized keys sign/encrypt)
     * @param origin         the manager's own USM engine (salt timers)
     * @return the final encoded message
     */
    public static byte[] finalizeRequest(SnmpMessage request, byte[] remoteEngineId,
                                         int engineBoots, int engineTime,
                                         UsmUser user, UsmEngine origin) {
        if (user == null
                || (user.authProtocol() == AuthProtocol.NONE
                && user.privProtocol() == PrivProtocol.NONE)) {
            return SnmpCodec.encodeMessage(request);
        }

        // 1. Privacy (RFC 3826 §3.1.2.1): encrypt the scoped data; the
        //    salt becomes the USM privacy parameters. The IV is built from
        //    the AUTHORITATIVE engine's boots/time — the same pair carried
        //    in this request's USM fields (the remote/agent engine) — so
        //    the responder can rebuild the IV from the message alone.
        //    (The origin engine contributes only the localized keys.)
        ScopedPdu scoped = request.scopedPdu();
        byte[] privParams = new byte[0];
        if (user.privProtocol() != PrivProtocol.NONE) {
            var enc = origin.encrypt(
                    SnmpCodec.encodeScopedPduBytes(scoped),
                    user, engineBoots, engineTime);
            privParams = enc.privParams();
            scoped = ScopedPdu.encrypted(scoped.contextEngineId(), scoped.contextName(),
                    enc.encryptedData());
        }

        // 2. Authentication (§4.4.2): sign the message with the zeroed
        //    auth placeholder, then substitute the digest.
        boolean hasAuth = user.authProtocol() != AuthProtocol.NONE;
        byte[] authParams = hasAuth ? new byte[12] : new byte[0];
        SnmpMessage toSign = withUsm(request, remoteEngineId, engineBoots, engineTime,
                user, authParams, privParams, scoped);
        if (hasAuth) {
            authParams = origin.computeAuth(SnmpCodec.encodeMessage(toSign), user);
        }
        SnmpMessage finalMessage = withUsm(toSign, remoteEngineId, engineBoots, engineTime,
                user, authParams, privParams, scoped);
        return SnmpCodec.encodeMessage(finalMessage);
    }

    /** Rebuilds a message with the given USM security parameters and scoped data. */
    private static SnmpMessage withUsm(SnmpMessage base, byte[] remoteEngineId,
                                       int engineBoots, int engineTime,
                                       UsmUser user, byte[] authParams, byte[] privParams,
                                       ScopedPdu scoped) {
        return SnmpMessage.builder()
                .msgVersion(SnmpMessage.VERSION_3)
                .msgId(base.msgId())
                .msgMaxSize(base.msgMaxSize())
                .msgFlags(base.msgFlags())
                .msgSecurityModel(SnmpMessage.SECURITY_MODEL_USM)
                .securityParams(SnmpCodec.encodeUsmSecurityParams(
                        new UsmSecurityParameters(
                                remoteEngineId != null ? remoteEngineId : new byte[0],
                                engineBoots, engineTime,
                                user.userName(), authParams, privParams)))
                .scopedPdu(scoped)
                .build();
    }

    /**
     * Decodes and security-checks a response message.
     *
     * <p>Privacy: an encrypted data field is decrypted with the REMOTE
     * engine's timing (the salt came from the responder — RFC 3414 §5.3).
     * Authentication: the digest is verified over the re-encoded message
     * with the zeroed auth placeholder (RFC 3414 §4.4.3) — BER encoding
     * is deterministic, so the re-encode is byte-identical to the
     * received message modulo the authParams.
     *
     * @param data the raw response datagram
     * @param user the USM user in effect (null for noAuthNoPriv/v2c)
     * @param origin the manager's USM engine
     * @return the validated response PDU
     * @throws IOException on an undecodable message, a bad digest, or a
     *                     non-Response PDU
     */
    public static SnmpPdu.Response decodeSecureResponse(byte[] data, UsmUser user,
                                                        UsmEngine origin) throws IOException {
        SnmpMessage msg = SnmpCodec.decodeMessage(data);

        if (user != null && user.authProtocol() != AuthProtocol.NONE) {
            UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(msg.securityParams());
            if (usm.authParams().length > 0) {
                // Verify BEFORE decryption: the digest covers the message
                // as received (ciphertext included).
                SnmpMessage canonical = withUsm(msg, usm.engineId(), usm.engineBoots(),
                        usm.engineTime(), user, new byte[12], usm.privParams(),
                        msg.scopedPdu());
                if (!origin.verifyAuth(SnmpCodec.encodeMessage(canonical), usm.authParams(), user)) {
                    throw new IOException("Response authentication failed (bad digest)");
                }
            }
        }

        if (user != null && user.privProtocol() != PrivProtocol.NONE
                && msg.scopedPdu().isEncrypted()) {
            UsmSecurityParameters usm = SnmpCodec.decodeUsmSecurityParams(msg.securityParams());
            byte[] decrypted = origin.decrypt(msg.scopedPdu().encryptedData(), user,
                    usm.privParams(), usm.engineBoots(), usm.engineTime());
            msg = withUsm(msg, usm.engineId(), usm.engineBoots(), usm.engineTime(),
                    user, usm.authParams(), usm.privParams(),
                    SnmpCodec.decodeScopedPduBytes(decrypted));
        }

        // A REPORT PDU (RFC 3416 tag [8]) is the agent's way of saying the
        // request was rejected or discovery is needed — RFC 3414 §4: the
        // discovery report carries the authoritative engine ID in the
        // USM parameters; net-snmp's security rejections (verified live:
        // wrong digest → REPORT usmStatsWrongDigests) ride the same PDU.
        // It is never a Response: fail the operation with the evidence
        // instead of a misleading "Expected Response PDU".
        if (msg.scopedPdu().pdu() instanceof SnmpPdu.Report report) {
            UsmSecurityParameters usm = msg.msgVersion() == SnmpMessage.VERSION_3
                    ? SnmpCodec.decodeUsmSecurityParams(msg.securityParams()) : null;
            throw new SnmpReportException(
                    "SNMP agent rejected the message: " + SnmpReportException.reason(report),
                    report, usm);
        }

        return decodeResponse(msg);
    }

    /**
     * Wraps a request PDU into the SNMPv3 message that is sent for it.
     *
     * @param msgId          the message ID (retransmissions keep it, RFC 3419)
     * @param securityLevel  the security level of the exchange
     * @param remoteEngineId the remote engine ID (may be null → empty)
     * @param engineBoots    the remote engine boots
     * @param engineTime     the remote engine time
     * @param user           the USM user (may be null → empty parameters)
     * @param pdu            the request PDU
     * @return the request message ready for encoding
     */
    public static SnmpMessage buildRequest(int msgId, SecurityLevel securityLevel,
                                           byte[] remoteEngineId, int engineBoots,
                                           int engineTime, UsmUser user, SnmpPdu pdu) {
        ScopedPdu scopedPdu = new ScopedPdu(
                remoteEngineId != null ? remoteEngineId : new byte[0], "", pdu);

        return SnmpMessage.builder()
                .msgId(msgId)
                .msgMaxSize(DEFAULT_MAX_SIZE)
                .securityLevel(securityLevel)
                .reportable(true)
                .scopedPdu(scopedPdu)
                .securityParams(buildSecurityParams(remoteEngineId, engineBoots,
                        engineTime, user))
                .build();
    }

    /**
     * Builds the SNMPv1/v2c request message: {@code version, community,
     * data} — no header-data field and no ScopedPdu context (RFC 3412
     * §4.1: in v1/v2c the {@code data} field is the PDU itself, and the
     * community string rides the security-parameters slot).
     *
     * @param msgId     the manager's bookkeeping message ID (not carried
     *                  on the wire in v1/v2c — matching is by PDU requestId)
     * @param community the community string
     * @param pdu       the request PDU
     * @return the request message ready for encoding
     */
    public static SnmpMessage buildRequestV2c(int msgId, String community, SnmpPdu pdu) {
        return SnmpMessage.builder()
                .msgVersion(SnmpMessage.VERSION_2C)
                .msgId(msgId)
                .msgSecurityModel(0)
                .securityParams(community.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .scopedPdu(new ScopedPdu(new byte[0], "", pdu))
                .build();
    }

    /**
     * Validates an already-decoded response message and returns its
     * {@link SnmpPdu.Response}.
     *
     * @param responseMsg the decoded response message
     * @return the response PDU
     * @throws IOException if the message does not carry a Response PDU
     */
    public static SnmpPdu.Response decodeResponse(SnmpMessage responseMsg) throws IOException {
        SnmpPdu responsePdu = responseMsg.scopedPdu().pdu();
        if (responsePdu instanceof SnmpPdu.Response resp) {
            return resp;
        }
        throw new IOException("Expected Response PDU, got: "
                + responsePdu.getClass().getSimpleName());
    }

    /**
     * Decodes an encoded response datagram and validates that it is a
     * {@link SnmpPdu.Response}.
     *
     * @param data the encoded response message
     * @return the response PDU
     * @throws IOException if the message is undecodable or not a Response
     */
    public static SnmpPdu.Response decodeResponse(byte[] data) throws IOException {
        return decodeResponse(SnmpCodec.decodeMessage(data));
    }
}
