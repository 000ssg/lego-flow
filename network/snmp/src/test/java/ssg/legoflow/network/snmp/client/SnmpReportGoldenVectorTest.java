package ssg.legoflow.network.snmp.client;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.UsmEngine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Golden vectors for the REPORT PDU (RFC 3416 tag [8]) — the exact bytes a
 * live net-snmp 5.9.4 {@code snmpd} (the debian:trixie interop-tests
 * fixture) emits for the two documented report shapes, captured on the
 * wire with tcpdump (interoperability rules: round-trip tests are not
 * proof — the decode path is pinned against reference bytes):
 *
 * <ol>
 *   <li><b>Engine discovery</b> (RFC 3414 §4): a request with a
 *       zero-length engine ID gets a Report carrying the authoritative
 *       engine ID in the USM parameters and the
 *       usmStatsUnknownEngineIDs counter (Counter32) as the varbind;</li>
 *   <li><b>Security rejection</b>: a request whose HMAC-SHA-96 digest
 *       fails verification gets a Report carrying the
 *       usmStatsWrongDigests counter (net-snmp discards AND reports —
 *       the reference source {@code snmpv3_make_report} /
 *       {@code usm_handle_report}); the report itself rides
 *       noAuthNoPriv with the user's name echoed.</li>
 * </ol>
 *
 * <p>Both vectors must decode into a {@link SnmpReportException} whose
 * {@code report()} and {@code usmParameters()} carry the fields the
 * discovery/rejection consumers read — a decode-path regression (wrong
 * PDU tag, truncated USM, misread counter) fails these, not a live run.
 */
class SnmpReportGoldenVectorTest {

    /** The captured agent engine ID (17 bytes: 0x80001f88 prefix + MAC + ifindex). */
    private static final byte[] AGENT_ENGINE_ID = {
            (byte) 0x80, 0x00, 0x1f, (byte) 0x88,
            (byte) 0x80, (byte) 0xe0, (byte) 0x8e, (byte) 0xa4, 0x77, 0x2e,
            (byte) 0x9f, 0x2b, 0x6b, 0x00, 0x00, 0x00, 0x00};
    private static final int AGENT_BOOTS = 1;
    private static final int AGENT_TIME = 0x0252; // 594

    private static final byte[] DISCOVERY_REPORT = hex(
            "30720201033011020479215db3020300ffe3040100020103042230200411"
            + "80001f8880e08ea4772e9f2b6b0000000002010102020252040004000400"
            + "3036041180001f8880e08ea4772e9f2b6b000000000400a81f020412da3000"
            + "0201000201003011300f060a2b060106030f01010400410106");

    private static final byte[] WRONG_DIGEST_REPORT = hex(
            "307d0201033011020479215db2020300ffe3040100020103042d302b0411"
            + "80001f8880e08ea4772e9f2b6b0000000002010102020252040b696e7465"
            + "726f7075736572040004003036041180001f8880e08ea4772e9f2b6b0000"
            + "00000400a81f020412da2fff0201000201003011300f060a2b060106030f"
            + "01010500410102");

    @Test
    void testDiscoveryReportDecodesToReportException() throws Exception {
        // user=null: no security checks, straight to the PDU-level report
        // branch of decodeSecureResponse.
        assertThatThrownBy(() -> SnmpMessageExchange.decodeSecureResponse(
                DISCOVERY_REPORT, null, new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C})))
                .isInstanceOf(SnmpReportException.class)
                .hasMessageContaining("usmStatsUnknownEngineIDs");
        try {
            SnmpMessageExchange.decodeSecureResponse(
                    DISCOVERY_REPORT, null, new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C}));
            throw new AssertionError("expected SnmpReportException");
        } catch (SnmpReportException e) {
            SnmpPdu.Report report = e.report();
            assertThat(report.requestId())
                    .as("the report must echo the probe's requestId").isEqualTo(0x12da3000);
            assertThat(report.errorStatus()).as("discovery reports carry noError").isZero();
            assertThat(report.varBindList()).hasSize(1);
            assertThat(report.varBindList().get(0).oid())
                    .isEqualTo(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS);
            // Counter32 (tag 0x41) — the agent's live usmStats counter
            // (snmpv3_make_report: ASN_COUNTER).
            assertThat(report.varBindList().get(0).value())
                    .isInstanceOf(SnmpValue.Counter32.class);
            assertThat(((SnmpValue.Counter32) report.varBindList().get(0).value()).value())
                    .isEqualTo(6L);

            UsmSecurityParameters usm = e.usmParameters();
            assertThat(usm.engineId())
                    .as("the report carries the authoritative engine ID")
                    .isEqualTo(AGENT_ENGINE_ID);
            assertThat(usm.engineBoots()).isEqualTo(AGENT_BOOTS);
            assertThat(usm.engineTime()).isEqualTo(AGENT_TIME);
            assertThat(usm.userName()).isEmpty();
            assertThat(usm.authParams()).isEmpty();
        }
    }

    @Test
    void testWrongDigestReportDecodesToReportException() throws Exception {
        assertThatThrownBy(() -> SnmpMessageExchange.decodeSecureResponse(
                WRONG_DIGEST_REPORT, null, new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C})))
                .isInstanceOf(SnmpReportException.class)
                .hasMessageContaining("authentication failure (usmStatsWrongDigests)");
        try {
            SnmpMessageExchange.decodeSecureResponse(
                    WRONG_DIGEST_REPORT, null, new UsmEngine(new byte[]{0x0A, 0x0B, 0x0C}));
            throw new AssertionError("expected SnmpReportException");
        } catch (SnmpReportException e) {
            SnmpPdu.Report report = e.report();
            assertThat(report.requestId()).isEqualTo(0x12da2fff);
            assertThat(report.errorStatus()).isZero();
            assertThat(report.varBindList().get(0).oid())
                    .isEqualTo(SnmpOids.USM_STATS_WRONG_DIGESTS);
            assertThat(((SnmpValue.Counter32) report.varBindList().get(0).value()).value())
                    .as("the agent's live usmStatsWrongDigests counter")
                    .isEqualTo(2L);

            UsmSecurityParameters usm = e.usmParameters();
            assertThat(usm.engineId()).isEqualTo(AGENT_ENGINE_ID);
            assertThat(usm.userName())
                    .as("the rejected user's name is echoed in the report")
                    .isEqualTo("interopuser");
            assertThat(usm.authParams())
                    .as("the report rides noAuthNoPriv — empty authParams")
                    .isEmpty();
        }
    }

    @Test
    void testReasonMappingCoversAllSixReportCounters() {
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_UNSUPPORTED_SEC_LEVELS)))
                .contains("usmStatsUnsupportedSecLevels");
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_NOT_IN_TIME_WINDOWS)))
                .contains("usmStatsNotInTimeWindows");
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_UNKNOWN_USER_NAMES)))
                .contains("usmStatsUnknownUserNames");
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS)))
                .contains("usmStatsUnknownEngineIDs");
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_WRONG_DIGESTS)))
                .contains("usmStatsWrongDigests");
        assertThat(SnmpReportException.reason(report(SnmpOids.USM_STATS_DECRYPTION_ERRORS)))
                .contains("usmStatsDecryptionErrors");
        assertThat(SnmpReportException.reason(
                new SnmpPdu.Report(0, 0, 0, VarBindList.empty())))
                .contains("no reason counter");
        assertThat(SnmpReportException.reason(report(
                ObjectIdentifier.parse("1.3.6.1.4.1.99999"))))
                .contains("unrecognized reason counter");
    }

    private static SnmpPdu.Report report(ObjectIdentifier oid) {
        return new SnmpPdu.Report(0, 0, 0,
                VarBindList.of(new VarBind(oid, new SnmpValue.Counter32(1))));
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
