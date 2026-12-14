package ssg.legoflow.network.snmp.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.UsmEngine;
import static org.assertj.core.api.Assertions.*;
/**
 * L2 tests for {@link SnmpRequestProcessor} — the transport-agnostic
 * agent core shared by both branches (enforce_dpdf Phase 6).
 *
 * <p>The wire layer is exercised through the stateless BER codec
 * (datagram-oriented: one message per packet — no stream accumulator,
 * contrast with LDAP's dual-mode codec): request bytes decode into a
 * message, the core answers, the response message encodes and decodes
 * back — the byte-level loop both branches run, without a network.
 */
class SnmpRequestProcessorTest {

    private static final byte[] ENGINE_ID = {0x01, 0x02, 0x03, 0x04};

    private MibTree mib;
    private SnmpRequestProcessor processor;

    @BeforeEach
    void setUp() {
        mib = new MibTree();
        mib.put("1.3.6.1.2.1.1.1.0", SnmpValue.OctetString.of("proc-agent"));
        mib.put("1.3.6.1.2.1.1.2.0", SnmpValue.Oid.of("1.3.6.1.4.1.99"));
        mib.put("1.3.6.1.2.1.1.3.0", new SnmpValue.TimeTicks(50000));
        mib.put("1.3.6.1.2.1.1.5.0", SnmpValue.OctetString.of("host"));
        processor = new SnmpRequestProcessor(mib, new UsmEngine(ENGINE_ID));
    }

    private static SnmpMessage requestMessage(int msgId, SnmpPdu pdu) {
        return SnmpMessage.builder()
                .msgId(msgId)
                .securityLevel(SecurityLevel.NO_AUTH_NO_PRIV)
                .securityParams(new byte[]{0x0A, 0x0B})
                .scopedPdu(new ScopedPdu(new byte[0], "", pdu))
                .build();
    }

    @Test
    void testProcessGetExistingOid() {
        var req = new SnmpPdu.GetRequest(1, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.Null.INSTANCE)));
        var resp = processor.processRequest(req);
        assertThat(resp).isInstanceOf(SnmpPdu.Response.class);
        var r = (SnmpPdu.Response) resp;
        assertThat(r.errorStatus()).isEqualTo(0);
        assertThat(r.varBindList().get(0).value()).isInstanceOf(SnmpValue.OctetString.class);
    }

    @Test
    void testProcessGetMissingOidReturnsNoSuchObject() {
        var req = new SnmpPdu.GetRequest(2, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.9.9.9.0"),
                        SnmpValue.Null.INSTANCE)));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.varBindList().get(0).value())
                .isSameAs(SnmpValue.NoSuchObject.INSTANCE);
    }

    @Test
    void testProcessGetNextWalks() {
        var req = new SnmpPdu.GetNextRequest(3, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.Null.INSTANCE)));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.varBindList().get(0).oid().toDottedString())
                .isEqualTo("1.3.6.1.2.1.1.2.0");
    }

    @Test
    void testProcessGetNextEndOfMibView() {
        var req = new SnmpPdu.GetNextRequest(4, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.9.9.9"),
                        SnmpValue.Null.INSTANCE)));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.varBindList().get(0).value())
                .isSameAs(SnmpValue.EndOfMibView.INSTANCE);
    }

    @Test
    void testProcessGetBulk() {
        var req = new SnmpPdu.GetBulkRequest(5, 0, 3,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.Null.INSTANCE)));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        // 3 reps: the three populated OIDs, then EndOfMibView padding stops
        // the walk at allEndOfMib.
        assertThat(r.varBindList()).hasSizeGreaterThanOrEqualTo(3);
    }

    @Test
    void testProcessSetAppliesToMibTree() {
        var req = new SnmpPdu.SetRequest(6, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"),
                        SnmpValue.OctetString.of("updated"))));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.errorStatus()).isEqualTo(0);
        assertThat(mib.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0")))
                .isEqualTo(SnmpValue.OctetString.of("updated"));
    }

    @Test
    void testProcessSetNullValueRejected() {
        var req = new SnmpPdu.SetRequest(7, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.5.0"),
                        SnmpValue.Null.INSTANCE)));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.errorStatus()).isEqualTo(17); // notWritable
        assertThat(r.errorIndex()).isEqualTo(1);
    }

    @Test
    void testProcessInformAcknowledged() {
        var req = new SnmpPdu.InformRequest(8, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.3.0"),
                        new SnmpValue.TimeTicks(1))));
        var r = (SnmpPdu.Response) processor.processRequest(req);
        assertThat(r.errorStatus()).isEqualTo(0);
        assertThat(r.requestId()).isEqualTo(8);
    }

    @Test
    void testProcessResponseAndTrapAnswerWithResourceUnavailable() {
        var trap = new SnmpPdu.TrapV2(9, 0, 0, VarBindList.empty());
        var r = (SnmpPdu.Response) processor.processRequest(trap);
        assertThat(r.errorStatus()).isEqualTo(5); // resourceUnavailable
    }

    @Test
    void testBuildResponseEchoesRequestEnvelope() {
        var request = requestMessage(42,
                new SnmpPdu.GetRequest(1, 0, 0,
                        VarBindList.of(new VarBind(
                                ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                                SnmpValue.Null.INSTANCE))));
        var responsePdu = processor.processRequest(request.scopedPdu().pdu());
        var response = processor.buildResponse(request, responsePdu);

        assertThat(response.msgId()).isEqualTo(42);
        assertThat(response.msgMaxSize()).isEqualTo(65507);
        assertThat(response.msgFlags()).isEqualTo(request.msgFlags());
        assertThat(response.msgSecurityModel()).isEqualTo(request.msgSecurityModel());
        assertThat(response.securityParams()).containsExactly(0x0A, 0x0B);
        assertThat(response.scopedPdu().pdu()).isSameAs(responsePdu);
        // The agent engine ID labels the response scoped PDU.
        assertThat(response.scopedPdu().contextEngineId()).isEqualTo(ENGINE_ID);
    }

    @Test
    void testByteLevelRoundTripThroughCodec() {
        // The full byte loop both branches run: request bytes → decode →
        // process → wrap → encode → decode → response PDU.
        var request = requestMessage(7,
                new SnmpPdu.GetRequest(1, 0, 0,
                        VarBindList.of(new VarBind(
                                ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                                SnmpValue.Null.INSTANCE))));
        byte[] requestBytes = SnmpCodec.encodeMessage(request);

        var decoded = SnmpCodec.decodeMessage(requestBytes);
        var responsePdu = processor.processRequest(decoded.scopedPdu().pdu());
        var response = processor.buildResponse(decoded, responsePdu);
        byte[] responseBytes = SnmpCodec.encodeMessage(response);

        var answer = SnmpCodec.decodeMessage(responseBytes);
        assertThat(answer.msgId()).isEqualTo(7);
        assertThat(answer.scopedPdu().pdu()).isInstanceOf(SnmpPdu.Response.class);
        var r = (SnmpPdu.Response) answer.scopedPdu().pdu();
        assertThat(((SnmpValue.OctetString) r.varBindList().get(0).value()).asString())
                .isEqualTo("proc-agent");
    }

    @Test
    void testBuildTrapV2EncodesAndDecodes() {
        var trap = processor.buildTrapV2(1234,
                ObjectIdentifier.parse("1.3.6.1.6.3.1.1.5.1"));
        byte[] bytes = SnmpCodec.encodeMessage(trap);
        var decoded = SnmpCodec.decodeMessage(bytes);
        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.TrapV2.class);
        var binds = ((SnmpPdu.TrapV2) decoded.scopedPdu().pdu()).varBindList();
        assertThat(binds).hasSizeGreaterThanOrEqualTo(2);
        assertThat(binds.get(0).value()).isInstanceOf(SnmpValue.TimeTicks.class);
        assertThat(binds.get(1).value()).isInstanceOf(SnmpValue.Oid.class);
        assertThat(processor.notificationsBuilt()).isEqualTo(1);
    }

    @Test
    void testBuildInformIsReportable() {
        var inform = processor.buildInform(42,
                ObjectIdentifier.parse("1.3.6.1.6.3.1.1.5.1"));
        assertThat(inform.isReportable()).isTrue();
        byte[] bytes = SnmpCodec.encodeMessage(inform);
        var decoded = SnmpCodec.decodeMessage(bytes);
        assertThat(decoded.scopedPdu().pdu()).isInstanceOf(SnmpPdu.InformRequest.class);
        assertThat(processor.notificationsBuilt()).isEqualTo(1);
    }

    @Test
    void testStatisticsCounters() {
        var req = requestMessage(1, new SnmpPdu.GetRequest(1, 0, 0,
                VarBindList.of(new VarBind(ObjectIdentifier.parse("1.3.6.1.2.1.1.1.0"),
                        SnmpValue.Null.INSTANCE))));
        processor.processRequest(req.scopedPdu().pdu());
        processor.processRequest(req.scopedPdu().pdu());
        processor.buildResponse(req, processor.processRequest(req.scopedPdu().pdu()));

        assertThat(processor.requestsProcessed()).isEqualTo(3);
        assertThat(processor.responsesBuilt()).isEqualTo(3);
        assertThat(processor.notificationsBuilt()).isEqualTo(0);
    }

    @Test
    void testAccessors() {
        assertThat(processor.mibTree()).isSameAs(mib);
        assertThat(processor.usmEngine().engineId()).isEqualTo(ENGINE_ID);
    }
}
