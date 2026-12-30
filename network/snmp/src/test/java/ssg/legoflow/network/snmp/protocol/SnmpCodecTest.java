package ssg.legoflow.network.snmp.protocol;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.client.SnmpMessageExchange;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * Tests for {@link SnmpCodec} BER encoding and decoding of SNMP messages.
 *
 * @since 0.1.0
 */
class SnmpCodecTest {

    // ── Message round-trip ──

    @Test
    void testEncodeDecodeGetRequestMessage() {
        VarBindList vbl = VarBindList.of(
                VarBind.ofNull("1.3.6.1.2.1.1.1.0"),
                VarBind.ofNull("1.3.6.1.2.1.1.3.0")
        );
        SnmpPdu pdu = new SnmpPdu.GetRequest(42, 0, 0, vbl);
        ScopedPdu scopedPdu = new ScopedPdu(new byte[]{0x01, 0x02}, "ctx", pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(100)
                .msgMaxSize(65507)
                .securityLevel(SecurityLevel.NO_AUTH_NO_PRIV)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.msgVersion()).isEqualTo(3);
        assertThat(decoded.msgId()).isEqualTo(100);
        assertThat(decoded.msgMaxSize()).isEqualTo(65507);
        assertThat(decoded.scopedPdu().contextName()).isEqualTo("ctx");
        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.GetRequest.class);

        SnmpPdu.GetRequest decodedPdu = (SnmpPdu.GetRequest) decoded.scopedPdu().pdu();
        assertThat(decodedPdu.requestId()).isEqualTo(42);
        assertThat(decodedPdu.varBindList().size()).isEqualTo(2);
    }

    @Test
    void testEncodeDecodeResponseMessage() {
        VarBindList vbl = VarBindList.of(
                new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.OctetString.of("Test System")),
                new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.3.0"),
                        new SnmpValue.TimeTicks(12345))
        );
        SnmpPdu pdu = new SnmpPdu.Response(42, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(101)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.Response.class);
        SnmpPdu.Response resp = (SnmpPdu.Response) decoded.scopedPdu().pdu();
        assertThat(resp.requestId()).isEqualTo(42);
        assertThat(resp.errorStatus()).isEqualTo(0);
        assertThat(resp.varBindList().size()).isEqualTo(2);
    }

    @Test
    void testEncodeDecodeSetRequestMessage() {
        VarBindList vbl = VarBindList.of(
                new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"),
                        SnmpValue.OctetString.of("NewName"))
        );
        SnmpPdu pdu = new SnmpPdu.SetRequest(7, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(200)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.SetRequest.class);
    }

    @Test
    void testEncodeDecodeGetNextRequestMessage() {
        VarBindList vbl = VarBindList.of(VarBind.ofNull("1.3.6.1.2.1.1"));
        SnmpPdu pdu = new SnmpPdu.GetNextRequest(10, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(300)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.GetNextRequest.class);
        assertThat(decoded.scopedPdu().pdu().requestId()).isEqualTo(10);
    }

    @Test
    void testEncodeDecodeGetBulkRequestMessage() {
        VarBindList vbl = VarBindList.of(
                VarBind.ofNull("1.3.6.1.2.1.2.2.1.1"),
                VarBind.ofNull("1.3.6.1.2.1.2.2.1.2")
        );
        SnmpPdu pdu = new SnmpPdu.GetBulkRequest(20, 0, 10, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(400)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.GetBulkRequest.class);
        SnmpPdu.GetBulkRequest bulk = (SnmpPdu.GetBulkRequest) decoded.scopedPdu().pdu();
        assertThat(bulk.nonRepeaters()).isEqualTo(0);
        assertThat(bulk.maxRepetitions()).isEqualTo(10);
    }

    @Test
    void testEncodeDecodeTrapV2Message() {
        VarBindList vbl = VarBindList.of(
                new VarBind(SnmpOids.SYS_UP_TIME, new SnmpValue.TimeTicks(5000)),
                new VarBind(SnmpOids.SNMP_TRAP_OID, SnmpValue.Oid.of("1.3.6.1.6.3.1.1.5.1"))
        );
        SnmpPdu pdu = new SnmpPdu.TrapV2(0, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(500)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.TrapV2.class);
    }

    @Test
    void testEncodeDecodeInformRequestMessage() {
        VarBindList vbl = VarBindList.of(
                new VarBind(SnmpOids.SYS_UP_TIME, new SnmpValue.TimeTicks(1000)),
                new VarBind(SnmpOids.SNMP_TRAP_OID, SnmpValue.Oid.of("1.3.6.1.6.3.1.1.5.2"))
        );
        SnmpPdu pdu = new SnmpPdu.InformRequest(15, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(600)
                .reportable(true)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.InformRequest.class);
        assertThat(decoded.isReportable()).isTrue();
    }

    @Test
    void testEncodeDecodeReportMessage() {
        // RFC 3416 tag [8]: the agent's discovery/rejection PDU — the
        // captured net-snmp reports carry a Counter32 reason counter.
        VarBindList vbl = VarBindList.of(
                new VarBind(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS,
                        new SnmpValue.Counter32(6)));
        SnmpPdu pdu = new SnmpPdu.Report(0x12da3000, 0, 0, vbl);
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);
        SnmpMessage msg = SnmpMessage.builder()
                .msgId(700)
                .scopedPdu(scopedPdu)
                .build();

        byte[] encoded = SnmpCodec.encodeMessage(msg);
        SnmpMessage decoded = SnmpCodec.decodeMessage(encoded);

        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.Report.class);
        SnmpPdu.Report report = (SnmpPdu.Report) decoded.scopedPdu().pdu();
        assertThat(report.requestId()).isEqualTo(0x12da3000);
        assertThat(report.errorStatus()).isZero();
        assertThat(report.errorIndex()).isZero();
        assertThat(report.varBindList().get(0).oid())
                .isEqualTo(SnmpOids.USM_STATS_UNKNOWN_ENGINE_IDS);
        assertThat(((SnmpValue.Counter32) report.varBindList().get(0).value()).value())
                .isEqualTo(6L);
    }

    @Test
    void testV2cGetMatchesNetSnmpWireLayout() {
        // Golden bytes captured from a live net-snmp 5.9.4 client (v2c GET
        // of sysDescr.0, community "public"): version, community, then the
        // GetRequest [0] with the FIELD TLVs AS DIRECT CONTENT — requestId
        // first, no inner SEQUENCE. A round-trip test cannot catch a layout
        // regression (both sides of this codec would agree); only the
        // reference bytes pin it.
        SnmpPdu.GetRequest pdu = new SnmpPdu.GetRequest(0x1d1a76f6, 0, 0,
                VarBindList.of(VarBind.ofNull("1.3.6.1.2.1.1.1.0")));
        SnmpMessage msg = SnmpMessageExchange.buildRequestV2c(0, "public", pdu);

        byte[] wire = SnmpCodec.encodeMessage(msg);
        assertThat(byteToHex(wire)).isEqualTo(
                "302902010104067075626c6963a01c02041d1a76f6020100020100"
                        + "300e300c06082b060102010101000500");
    }

    @Test
    void testDecodeNetSnmpV2cResponse() {
        // Golden bytes: the net-snmp 5.9.4 agent's reply to that same GET —
        // version, community, then Response [2] with the FIELD TLVs as
        // direct content. Pins the 3-element message decode path (a guard
        // that rejected 3-element messages made every v2c round trip fail
        // at decode).
        byte[] wire = hexToBytes(
                "30819302010104067075626c6963a2818502041d1a76f6020100020100"
                        + "3077307506082b0601020101010004694c696e75782064373632"
                        + "323165323736376420362e382e302d3131372d67656e657269"
                        + "6320233131372d5562756e747520534d5020505245454d5054"
                        + "5f44594e414d494320546875204d61792020372031373a3236"
                        + "3a33372055544320323032362061617263683634");
        SnmpMessage msg = SnmpCodec.decodeMessage(wire);
        assertThat(msg.msgVersion()).isEqualTo(SnmpMessage.VERSION_2C);
        assertThat(new String(msg.securityParams(), java.nio.charset.StandardCharsets.US_ASCII))
                .isEqualTo("public");

        assertThat(msg.scopedPdu().pdu()).isInstanceOf(SnmpPdu.Response.class);
        SnmpPdu.Response response = (SnmpPdu.Response) msg.scopedPdu().pdu();
        assertThat(response.requestId()).isEqualTo(0x1d1a76f6);
        assertThat(response.errorStatus()).isZero();
        assertThat(response.errorIndex()).isZero();
        assertThat(response.varBindList()).hasSize(1);
        assertThat(response.varBindList().get(0).oid())
                .isEqualTo(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"));
        assertThat(((SnmpValue.OctetString) response.varBindList().get(0).value()).asString())
                .startsWith("Linux");
    }

    @Test
    void testDecodeNetSnmpV3AuthPrivResponse() {
        // Golden bytes: the net-snmp 5.9.4 agent's ENCRYPTED authPriv
        // RESPONSE captured live (a 160 B datagram in the UDP 161
        // exchange). Structure per RFC 3412: version, msgGlobalData,
        // the USM security parameters OCTET STRING (a 6-element
        // SEQUENCE — engineId/boots/time/userName/authParams/privParams,
        // RFC 3414 §2.4, no protocol OIDs on the wire), then the scoped
        // data: a ScopedPdu SEQUENCE whose data field is the CIPHERTEXT
        // OCTET STRING when privacy is in effect (RFC 3826) — NOT a PDU.
        // The message is > 127 B, so the outer length rides the
        // long form (81 9d).
        byte[] wire = hexToBytes(
                "30819d020103301102041ab8d77f020300ffe3040103020103"
                        + "0441303f041180001f8880e08ea4772e9f2b6b00000000"
                        + "02010102020251040b696e7465726f7075736572"
                        + "040c5c61c18db62c6d7fab5bb43a0408dd201f4299d45fd1"
                        + "0442b3ffcb7555e5f1db3d8c39cad873c81ec426f8c3bf95"
                        + "e222ba849ad055638be90ed4ddbcf06d5a8c49fd979858b"
                        + "97ad5e9b7440960ddb0e4f1905df6a76e48a648bd");
        SnmpMessage msg = SnmpCodec.decodeMessage(wire);
        assertThat(msg.msgVersion()).isEqualTo(SnmpMessage.VERSION_3);
        assertThat(msg.msgId()).isEqualTo(0x1ab8d77f);
        assertThat(msg.msgMaxSize()).isEqualTo(65507);
        assertThat(msg.msgSecurityModel()).isEqualTo(SnmpMessage.SECURITY_MODEL_USM);

        var usm = SnmpCodec.decodeUsmSecurityParams(msg.securityParams());
        assertThat(usm.engineId()).hasSize(17);
        assertThat(usm.engineId()[0]).isEqualTo((byte) 0x80);
        assertThat(usm.engineBoots()).isEqualTo(1);
        assertThat(usm.engineTime()).isEqualTo(0x0251);
        assertThat(usm.userName()).isEqualTo("interopuser");
        assertThat(usm.authParams()).hasSize(12);
        assertThat(usm.privParams()).isEqualTo(hexToBytes("dd201f4299d45fd1"));

        assertThat(msg.scopedPdu().isEncrypted())
                .as("a privacy-level response carries ciphertext, not a PDU").isTrue();
        assertThat(msg.scopedPdu().encryptedData()).hasSize(66);
    }

    // ── VarBind value types ──

    @Test
    void testEncodeDecodeInteger32Value() {
        VarBind vb = new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.7.0"),
                new SnmpValue.Integer32(72));
        var seq = SnmpCodec.encodeVarBind(vb);
        VarBind decoded = SnmpCodec.decodeVarBind(seq);

        assertThat(decoded.value()).isInstanceOf(SnmpValue.Integer32.class);
        assertThat(((SnmpValue.Integer32) decoded.value()).value()).isEqualTo(72);
    }

    @Test
    void testEncodeDecodeNegativeInteger32Value() {
        VarBind vb = new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.7.0"),
                new SnmpValue.Integer32(-42));
        var seq = SnmpCodec.encodeVarBind(vb);
        VarBind decoded = SnmpCodec.decodeVarBind(seq);

        assertThat(((SnmpValue.Integer32) decoded.value()).value()).isEqualTo(-42);
    }

    @Test
    void testEncodeDecodeOctetStringValue() {
        VarBind vb = new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                SnmpValue.OctetString.of("Hello SNMP"));
        var seq = SnmpCodec.encodeVarBind(vb);
        VarBind decoded = SnmpCodec.decodeVarBind(seq);

        assertThat(decoded.value()).isInstanceOf(SnmpValue.OctetString.class);
        assertThat(((SnmpValue.OctetString) decoded.value()).asString()).isEqualTo("Hello SNMP");
    }

    @Test
    void testEncodeDecodeOidValue() {
        VarBind vb = new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.2.0"),
                SnmpValue.Oid.of("1.3.6.1.4.1.99"));
        var seq = SnmpCodec.encodeVarBind(vb);
        VarBind decoded = SnmpCodec.decodeVarBind(seq);

        assertThat(decoded.value()).isInstanceOf(SnmpValue.Oid.class);
        assertThat(((SnmpValue.Oid) decoded.value()).value().toDottedString())
                .isEqualTo("1.3.6.1.4.1.99");
    }

    @Test
    void testEncodeDecodeNullValue() {
        VarBind vb = VarBind.ofNull("1.3.6.1.2.1.1.1.0");
        var seq = SnmpCodec.encodeVarBind(vb);
        VarBind decoded = SnmpCodec.decodeVarBind(seq);

        assertThat(decoded.value()).isInstanceOf(SnmpValue.Null.class);
    }

    // ── USM Security Parameters ──

    @Test
    void testEncodeDecodeUsmSecurityParams() {
        UsmSecurityParameters params = new UsmSecurityParameters(
                new byte[]{0x01, 0x02, 0x03, 0x04},
                5, 100, "admin",
                new byte[12], new byte[8]);

        byte[] encoded = SnmpCodec.encodeUsmSecurityParams(params);
        UsmSecurityParameters decoded = SnmpCodec.decodeUsmSecurityParams(encoded);

        assertThat(decoded.engineId()).containsExactly(0x01, 0x02, 0x03, 0x04);
        assertThat(decoded.engineBoots()).isEqualTo(5);
        assertThat(decoded.engineTime()).isEqualTo(100);
        assertThat(decoded.userName()).isEqualTo("admin");
        assertThat(decoded.authParams()).hasSize(12);
        assertThat(decoded.privParams()).hasSize(8);
    }

    @Test
    void testDecodeEmptyUsmSecurityParams() {
        UsmSecurityParameters decoded = SnmpCodec.decodeUsmSecurityParams(new byte[0]);
        assertThat(decoded.userName()).isEmpty();
        assertThat(decoded.engineBoots()).isEqualTo(0);
    }

    // ── Scoped PDU ──

    @Test
    void testScopedPduRoundTrip() {
        SnmpPdu pdu = new SnmpPdu.GetRequest(1, 0, 0,
                VarBindList.of(VarBind.ofNull("1.3.6.1.2.1.1.1.0")));
        ScopedPdu scopedPdu = new ScopedPdu(
                new byte[]{(byte) 0x80, 0x00, 0x01}, "myContext", pdu);

        byte[] encoded = SnmpCodec.encodeScopedPduBytes(scopedPdu);
        ScopedPdu decoded = SnmpCodec.decodeScopedPduBytes(encoded);

        assertThat(decoded.contextEngineId()).containsExactly((byte) 0x80, 0x00, 0x01);
        assertThat(decoded.contextName()).isEqualTo("myContext");
        assertThat(decoded.pdu()).isInstanceOf(SnmpPdu.GetRequest.class);
    }

    // ── Security level flags ──

    @Test
    void testSecurityLevelInMessage() {
        SnmpPdu pdu = new SnmpPdu.GetRequest(1, 0, 0, VarBindList.empty());
        ScopedPdu scopedPdu = ScopedPdu.of(pdu);

        SnmpMessage msg = SnmpMessage.builder()
                .msgId(1)
                .securityLevel(SecurityLevel.AUTH_PRIV)
                .reportable(true)
                .scopedPdu(scopedPdu)
                .build();

        assertThat(msg.securityLevel()).isEqualTo(SecurityLevel.AUTH_PRIV);
        assertThat(msg.isReportable()).isTrue();
        assertThat(msg.msgFlags() & 0x03).isEqualTo(0x03);
        assertThat(msg.msgFlags() & 0x04).isEqualTo(0x04);
    }

    // ── Error handling ──

    @Test
    void testDecodeMalformedMessageThrows() {
        assertThatThrownBy(() -> SnmpCodec.decodeMessage(new byte[]{0x00, 0x01}))
                .isInstanceOf(SnmpCodecException.class);
    }

    @Test
    void testEncodeDecodeEmptyVarBindList() {
        VarBindList empty = VarBindList.empty();
        var seq = SnmpCodec.encodeVarBindList(empty);
        VarBindList decoded = SnmpCodec.decodeVarBindList(seq);
        assertThat(decoded.isEmpty()).isTrue();
    }

    private static String byteToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] hexToBytes(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
