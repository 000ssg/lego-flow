package ssg.legoflow.network.snmp.client;

import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.SnmpOids;
import ssg.legoflow.network.snmp.protocol.SnmpPdu;
import ssg.legoflow.network.snmp.protocol.UsmSecurityParameters;
import java.io.IOException;

/**
 * The agent rejected the request and answered with a REPORT PDU (RFC 3416
 * tag [8]) instead of a Response.
 *
 * <p>Two documented shapes, both verified live against net-snmp 5.9.4
 * (capture + the reference source, {@code snmpv3_make_report}):
 * <ul>
 *   <li><b>Engine discovery</b> (RFC 3414 §4): a request with a
 *       zero-length engine ID is answered with a Report carrying the
 *       authoritative engine ID in the message's USM security parameters
 *       and the usmStatsUnknownEngineIDs counter in the varBindList. The
 *       {@link #usmParameters()} here is the discovery channel.</li>
 *   <li><b>Security rejection</b>: an unauthenticated/undecryptable
 *       message is discarded (RFC 3414 §3.3) and net-snmp ADDITIONALLY
 *       reports the reason — usmStatsWrongDigests for an authentication
 *       failure, plus unknownUserName / notInTimeWindow /
 *       unsupportedSecurityLevel / decryptionError. The manager must
 *       fail the operation with this evidence, never succeed, and never
 *       wait out the timeout.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public class SnmpReportException extends IOException {

    private final SnmpPdu.Report report;
    private final UsmSecurityParameters usmParameters;

    public SnmpReportException(String message, SnmpPdu.Report report,
                               UsmSecurityParameters usmParameters) {
        super(message);
        this.report = report;
        this.usmParameters = usmParameters;
    }

    /** The Report PDU (its varBindList carries the usmStats reason counter). */
    public SnmpPdu.Report report() {
        return report;
    }

    /**
     * The report message's USM security parameters — for a discovery
     * report these carry the authoritative engine ID/boots/time (RFC 3414
     * §4); for a security-rejection report the user's name. Null for a
     * non-v3 message.
     */
    public UsmSecurityParameters usmParameters() {
        return usmParameters;
    }

    /**
     * Maps the report's reason-counter varbind (the SNMP-USER-BASED-SM-MIB
     * usmStats subtree, 1.3.6.1.6.3.15.1.1.x) to a human-readable reason.
     *
     * @param report the Report PDU
     * @return the reason description
     */
    public static String reason(SnmpPdu.Report report) {
        if (report.varBindList().isEmpty()) {
            return "agent report (no reason counter)";
        }
        return switch (report.varBindList().get(0).oid()) {
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_UNSUPPORTED_SEC_LEVELS) ->
                    "unsupported security level (usmStatsUnsupportedSecLevels)";
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_NOT_IN_TIME_WINDOWS) ->
                    "not in time window (usmStatsNotInTimeWindows)";
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_UNKNOWN_USER_NAMES) ->
                    "unknown user name (usmStatsUnknownUserNames)";
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS) ->
                    "unknown engine ID — engine discovery (RFC 3414 §4); the report's "
                            + "USM parameters carry the authoritative engine ID "
                            + "(usmStatsUnknownEngineIDs)";
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_WRONG_DIGESTS) ->
                    "authentication failure (usmStatsWrongDigests)";
            case ObjectIdentifier var when var.equals(SnmpOids.USM_STATS_DECRYPTION_ERRORS) ->
                    "decryption error (usmStatsDecryptionErrors)";
            default -> "agent report (unrecognized reason counter)";
        };
    }
}
