package ssg.legoflow.network.snmp.client;

import ssg.legoflow.network.snmp.protocol.*;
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
        UsmSecurityParameters params = new UsmSecurityParameters(
                remoteEngineId != null ? remoteEngineId : new byte[0],
                engineBoots,
                engineTime,
                user.userName(),
                new byte[12], // placeholder for auth
                new byte[0]
        );
        return SnmpCodec.encodeUsmSecurityParams(params);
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
     * Decodes an encoded response datagram and validates that it is a
     * {@link SnmpPdu.Response}.
     *
     * @param data the encoded response message
     * @return the response PDU
     * @throws IOException if the message is undecodable or not a Response
     */
    public static SnmpPdu.Response decodeResponse(byte[] data) throws IOException {
        SnmpMessage responseMsg = SnmpCodec.decodeMessage(data);
        SnmpPdu responsePdu = responseMsg.scopedPdu().pdu();
        if (responsePdu instanceof SnmpPdu.Response resp) {
            return resp;
        }
        throw new IOException("Expected Response PDU, got: "
                + responsePdu.getClass().getSimpleName());
    }
}
