package ssg.legoflow.network.snmp.server;

import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.UsmEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
/**
 * Transport-agnostic SNMP agent core (enforce_dpdf Phase 6).
 *
 * <p>Owns the request→MIB→response mapping and the SNMPv3 message
 * envelope construction that both transport branches share: the
 * direct-socket {@link SnmpAgent} delegates here and supplies the
 * datagram I/O; the DP/DF/service branch (
 * {@code SnmpAgentService}/{@code SnmpAgentChannelHandler}) delegates here
 * and drives the same methods from manager-fired datagram events on a
 * {@code UdpDataChannel}. Only where the bytes come from differs — the
 * protocol logic is this one class (WIP.md Phase 6, PLAN.md §5 step 2).
 *
 * <p>Thread-safe: stateless beyond the {@link MibTree}, the {@link UsmEngine},
 * and the message-ID counter.
 *
 * @since 0.3.0
 */
public final class SnmpRequestProcessor {

    /** Maximum SNMP message size (RFC 3412). */
    public static final int MSG_MAX_SIZE = 65507;

    private final MibTree mibTree;
    private final UsmEngine usmEngine;
    private final AtomicInteger msgIdCounter = new AtomicInteger(1);

    /** Requests processed (GET/GETNEXT/GETBULK/SET/INFORM + others). */
    private final LongAdder requestsProcessed = new LongAdder();
    /** Response messages built. */
    private final LongAdder responsesBuilt = new LongAdder();
    /** Trap/Inform notification messages built. */
    private final LongAdder notificationsBuilt = new LongAdder();

    /**
     * Creates a processor over the given MIB tree and USM engine.
     *
     * @param mibTree   the MIB tree to answer requests against
     * @param usmEngine the USM engine (its engineId labels responses)
     */
    public SnmpRequestProcessor(MibTree mibTree, UsmEngine usmEngine) {
        this.mibTree = mibTree;
        this.usmEngine = usmEngine;
    }

    /** Returns the MIB tree this processor answers against. */
    public MibTree mibTree() {
        return mibTree;
    }

    /** Returns the USM engine whose engineId labels responses. */
    public UsmEngine usmEngine() {
        return usmEngine;
    }

    /** Returns the number of requests processed since creation. */
    public long requestsProcessed() {
        return requestsProcessed.sum();
    }

    /** Returns the number of response messages built since creation. */
    public long responsesBuilt() {
        return responsesBuilt.sum();
    }

    /** Returns the number of trap/inform messages built since creation. */
    public long notificationsBuilt() {
        return notificationsBuilt.sum();
    }

    /**
     * Processes an SNMP request PDU against the MIB tree.
     *
     * @param requestPdu the request PDU
     * @return the response PDU
     */
    public SnmpPdu processRequest(SnmpPdu requestPdu) {
        requestsProcessed.increment();
        responsesBuilt.increment();
        return switch (requestPdu) {
            case SnmpPdu.GetRequest req -> processGet(req);
            case SnmpPdu.GetNextRequest req -> processGetNext(req);
            case SnmpPdu.GetBulkRequest req -> processGetBulk(req);
            case SnmpPdu.SetRequest req -> processSet(req);
            case SnmpPdu.InformRequest req -> processInform(req);
            case SnmpPdu.Response _, SnmpPdu.TrapV2 _, SnmpPdu.Report _ ->
                    new SnmpPdu.Response(requestPdu.requestId(), 5, 0, VarBindList.empty());
        };
    }

    private SnmpPdu.Response processGet(SnmpPdu.GetRequest req) {
        List<VarBind> resultBindings = new ArrayList<>();
        int errorStatus = 0;
        int errorIndex = 0;

        for (int i = 0; i < req.varBindList().size(); i++) {
            VarBind vb = req.varBindList().get(i);
            SnmpValue value = mibTree.get(vb.oid());
            if (value != null) {
                resultBindings.add(new VarBind(vb.oid(), value));
            } else {
                resultBindings.add(new VarBind(vb.oid(), SnmpValue.NoSuchObject.INSTANCE));
            }
        }

        return new SnmpPdu.Response(req.requestId(), errorStatus, errorIndex,
                VarBindList.of(resultBindings));
    }

    private SnmpPdu.Response processGetNext(SnmpPdu.GetNextRequest req) {
        List<VarBind> resultBindings = new ArrayList<>();

        for (VarBind vb : req.varBindList()) {
            Map.Entry<ObjectIdentifier, SnmpValue> next = mibTree.getNext(vb.oid());
            if (next != null) {
                resultBindings.add(new VarBind(next.getKey(), next.getValue()));
            } else {
                resultBindings.add(new VarBind(vb.oid(), SnmpValue.EndOfMibView.INSTANCE));
            }
        }

        return new SnmpPdu.Response(req.requestId(), 0, 0,
                VarBindList.of(resultBindings));
    }

    private SnmpPdu.Response processGetBulk(SnmpPdu.GetBulkRequest req) {
        List<VarBind> resultBindings = new ArrayList<>();
        int nonRepeaters = Math.min(req.nonRepeaters(), req.varBindList().size());
        int maxReps = req.maxRepetitions();

        // Process non-repeaters (like GETNEXT)
        for (int i = 0; i < nonRepeaters; i++) {
            VarBind vb = req.varBindList().get(i);
            Map.Entry<ObjectIdentifier, SnmpValue> next = mibTree.getNext(vb.oid());
            if (next != null) {
                resultBindings.add(new VarBind(next.getKey(), next.getValue()));
            } else {
                resultBindings.add(new VarBind(vb.oid(), SnmpValue.EndOfMibView.INSTANCE));
            }
        }

        // Process repeaters
        int repeaterCount = req.varBindList().size() - nonRepeaters;
        if (repeaterCount > 0) {
            ObjectIdentifier[] currentOids = new ObjectIdentifier[repeaterCount];
            for (int i = 0; i < repeaterCount; i++) {
                currentOids[i] = req.varBindList().get(nonRepeaters + i).oid();
            }

            for (int rep = 0; rep < maxReps; rep++) {
                boolean allEndOfMib = true;
                for (int i = 0; i < repeaterCount; i++) {
                    Map.Entry<ObjectIdentifier, SnmpValue> next = mibTree.getNext(currentOids[i]);
                    if (next != null) {
                        resultBindings.add(new VarBind(next.getKey(), next.getValue()));
                        currentOids[i] = next.getKey();
                        allEndOfMib = false;
                    } else {
                        resultBindings.add(new VarBind(currentOids[i],
                                SnmpValue.EndOfMibView.INSTANCE));
                    }
                }
                if (allEndOfMib) break;
            }
        }

        return new SnmpPdu.Response(req.requestId(), 0, 0,
                VarBindList.of(resultBindings));
    }

    private SnmpPdu.Response processSet(SnmpPdu.SetRequest req) {
        // Validate all bindings first (two-phase commit)
        for (int i = 0; i < req.varBindList().size(); i++) {
            VarBind vb = req.varBindList().get(i);
            if (vb.value() instanceof SnmpValue.Null) {
                // Error: cannot set null value
                return new SnmpPdu.Response(req.requestId(), 17, i + 1,
                        req.varBindList()); // notWritable
            }
        }

        // Apply all changes
        for (VarBind vb : req.varBindList()) {
            mibTree.put(vb.oid(), vb.value());
        }

        return new SnmpPdu.Response(req.requestId(), 0, 0, req.varBindList());
    }

    private SnmpPdu.Response processInform(SnmpPdu.InformRequest req) {
        // Acknowledge the inform with a response
        return new SnmpPdu.Response(req.requestId(), 0, 0, req.varBindList());
    }

    // ── Response / notification envelope construction ──

    /**
     * Wraps a processed response PDU into the SNMPv3 message that answers
     * the given request: the request's message ID and security parameters
     * are echoed, and the agent's engine ID labels the scoped PDU
     * (RFC 3412).
     *
     * @param request      the request message that triggered the response
     * @param responsePdu  the processed response PDU
     * @return the response message ready for encoding
     */
    public SnmpMessage buildResponse(SnmpMessage request, SnmpPdu responsePdu) {
        ScopedPdu responseScopedPdu = new ScopedPdu(
                usmEngine.engineId(), "", responsePdu);

        return SnmpMessage.builder()
                .msgId(request.msgId())
                .msgMaxSize(MSG_MAX_SIZE)
                .msgFlags(request.msgFlags())
                .msgSecurityModel(request.msgSecurityModel())
                .securityParams(request.securityParams())
                .scopedPdu(responseScopedPdu)
                .build();
    }

    /**
     * Builds a TrapV2 notification message for the given target payload.
     *
     * @param sysUpTime the sysUpTime value in hundredths of a second
     * @param trapOid   the trap OID
     * @param varBinds  additional variable bindings
     * @return the encoded-ready trap message
     */
    public SnmpMessage buildTrapV2(long sysUpTime, ObjectIdentifier trapOid,
                                   VarBind... varBinds) {
        notificationsBuilt.increment();
        List<VarBind> allBinds = new ArrayList<>();
        allBinds.add(new VarBind(SnmpOids.SYS_UP_TIME, new SnmpValue.TimeTicks(sysUpTime)));
        allBinds.add(new VarBind(SnmpOids.SNMP_TRAP_OID, new SnmpValue.Oid(trapOid)));
        allBinds.addAll(List.of(varBinds));

        SnmpPdu trapPdu = new SnmpPdu.TrapV2(0, 0, 0, VarBindList.of(allBinds));
        ScopedPdu scopedPdu = new ScopedPdu(usmEngine.engineId(), "", trapPdu);

        return SnmpMessage.builder()
                .msgId(msgIdCounter.getAndIncrement())
                .msgMaxSize(MSG_MAX_SIZE)
                .scopedPdu(scopedPdu)
                .build();
    }

    /**
     * Builds an InformRequest notification message for the given target
     * payload (reportable: the receiver must acknowledge).
     *
     * @param sysUpTime the sysUpTime value in hundredths of a second
     * @param trapOid   the inform OID
     * @param varBinds  additional variable bindings
     * @return the encoded-ready inform message
     */
    public SnmpMessage buildInform(long sysUpTime, ObjectIdentifier trapOid,
                                   VarBind... varBinds) {
        notificationsBuilt.increment();
        List<VarBind> allBinds = new ArrayList<>();
        allBinds.add(new VarBind(SnmpOids.SYS_UP_TIME, new SnmpValue.TimeTicks(sysUpTime)));
        allBinds.add(new VarBind(SnmpOids.SNMP_TRAP_OID, new SnmpValue.Oid(trapOid)));
        allBinds.addAll(List.of(varBinds));

        SnmpPdu informPdu = new SnmpPdu.InformRequest(
                msgIdCounter.getAndIncrement(), 0, 0, VarBindList.of(allBinds));
        ScopedPdu scopedPdu = new ScopedPdu(usmEngine.engineId(), "", informPdu);

        return SnmpMessage.builder()
                .msgId(msgIdCounter.getAndIncrement())
                .msgMaxSize(MSG_MAX_SIZE)
                .reportable(true)
                .scopedPdu(scopedPdu)
                .build();
    }
}
