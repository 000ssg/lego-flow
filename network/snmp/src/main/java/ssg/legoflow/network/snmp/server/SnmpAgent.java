package ssg.legoflow.network.snmp.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.network.common.oid.ObjectIdentifier;
import ssg.legoflow.network.snmp.protocol.*;
import ssg.legoflow.network.snmp.security.UsmEngine;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
/**
 * SNMPv3 agent (server) — direct-socket transport branch.
 *
 * <p>Listens for SNMP requests on a UDP port, processes them against a
 * {@link MibTree}, and returns responses. Supports GET, GETNEXT, GETBULK,
 * and SET operations. Can also send traps and inform notifications.
 *
 * <p>The protocol logic lives in the transport-agnostic
 * {@link SnmpRequestProcessor}, which the DP/DF/service branch drives from
 * manager-fired datagram events on a {@code UdpDataChannel}; this class
 * supplies the datagram I/O (virtual-thread accept loop, per-request
 * virtual thread) and delegates every protocol decision to the processor
 * (enforce_dpdf Phase 6 — both branches, one core).
 *
 * <p>This class is thread-safe.
 *
 * @since 0.1.0
 */
public final class SnmpAgent implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SnmpAgent.class);

    /** Default SNMP agent port. */
    public static final int DEFAULT_PORT = 161;

    private final DatagramSocket socket;
    private final SnmpRequestProcessor processor;
    private volatile boolean running;

    /**
     * Creates an SNMP agent bound to the given port.
     *
     * @param port      the UDP port to listen on
     * @param mibTree   the MIB tree
     * @param usmEngine the USM engine for security
     * @throws IOException if the socket cannot be bound
     */
    public SnmpAgent(int port, MibTree mibTree, UsmEngine usmEngine) throws IOException {
        this.socket = new DatagramSocket(port);
        this.processor = new SnmpRequestProcessor(mibTree, usmEngine);
        LOG.debug("SNMP agent bound to port {}", port);
    }

    /**
     * Creates an SNMP agent bound to a random available port.
     *
     * @param mibTree   the MIB tree
     * @param usmEngine the USM engine for security
     * @throws IOException if the socket cannot be created
     */
    public SnmpAgent(MibTree mibTree, UsmEngine usmEngine) throws IOException {
        this(0, mibTree, usmEngine);
    }

    /**
     * Returns the local port this agent is listening on.
     *
     * @return the local port
     */
    public int localPort() {
        return socket.getLocalPort();
    }

    /**
     * Returns the MIB tree.
     *
     * @return the MIB tree
     */
    public MibTree mibTree() {
        return processor.mibTree();
    }

    /**
     * Returns the USM engine.
     *
     * @return the USM engine
     */
    public UsmEngine usmEngine() {
        return processor.usmEngine();
    }

    /**
     * Returns the transport-agnostic request processor (the shared core).
     *
     * @return the request processor
     */
    public SnmpRequestProcessor processor() {
        return processor;
    }

    /**
     * Starts the agent, listening for incoming requests.
     */
    public void start() {
        if (running) {
            throw new IllegalStateException("Agent already running");
        }
        running = true;
        Thread.ofVirtual().name("snmp-agent").start(this::acceptLoop);
        LOG.info("SNMP agent started on port {}", socket.getLocalPort());
    }

    private void acceptLoop() {
        byte[] buf = new byte[SnmpRequestProcessor.MSG_MAX_SIZE];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                byte[] data = new byte[packet.getLength()];
                System.arraycopy(packet.getData(), packet.getOffset(), data, 0, packet.getLength());

                InetAddress clientAddr = packet.getAddress();
                int clientPort = packet.getPort();

                Thread.ofVirtual().name("snmp-request-handler").start(() ->
                        handleRequest(data, clientAddr, clientPort));
            } catch (IOException e) {
                if (running) {
                    LOG.error("Error receiving request", e);
                }
            }
        }
    }

    private void handleRequest(byte[] data, InetAddress clientAddr, int clientPort) {
        try {
            SnmpMessage request = SnmpCodec.decodeMessage(data);
            SnmpPdu responsePdu = processor.processRequest(request.scopedPdu().pdu());
            SnmpMessage response = processor.buildResponse(request, responsePdu);

            byte[] responseData = SnmpCodec.encodeMessage(response);
            DatagramPacket responsePacket = new DatagramPacket(
                    responseData, responseData.length, clientAddr, clientPort);
            socket.send(responsePacket);
        } catch (Exception e) {
            LOG.error("Error handling request from {}:{}", clientAddr, clientPort, e);
        }
    }

    /**
     * Processes an SNMP request PDU against the MIB tree
     * (delegates to the shared {@link SnmpRequestProcessor}).
     *
     * @param requestPdu the request PDU
     * @return the response PDU
     */
    public SnmpPdu processRequest(SnmpPdu requestPdu) {
        return processor.processRequest(requestPdu);
    }

    // ── Trap/Inform Sending ──

    /**
     * Sends a TrapV2 notification to the specified target.
     *
     * @param targetHost the target hostname or IP
     * @param targetPort the target port (typically 162)
     * @param sysUpTime  the sysUpTime value in hundredths of a second
     * @param trapOid    the trap OID
     * @param varBinds   additional variable bindings
     * @throws IOException if sending fails
     */
    public void sendTrapV2(String targetHost, int targetPort, long sysUpTime,
                           ObjectIdentifier trapOid, VarBind... varBinds)
            throws IOException {
        SnmpMessage msg = processor.buildTrapV2(sysUpTime, trapOid, varBinds);
        byte[] data = SnmpCodec.encodeMessage(msg);
        InetAddress address = InetAddress.getByName(targetHost);
        DatagramPacket packet = new DatagramPacket(data, data.length, address, targetPort);
        socket.send(packet);
        LOG.debug("Sent TrapV2 to {}:{}", targetHost, targetPort);
    }

    /**
     * Sends an InformRequest notification to the specified target.
     *
     * @param targetHost the target hostname or IP
     * @param targetPort the target port
     * @param sysUpTime  the sysUpTime value
     * @param trapOid    the trap OID
     * @param varBinds   additional variable bindings
     * @throws IOException if sending fails
     */
    public void sendInform(String targetHost, int targetPort, long sysUpTime,
                           ObjectIdentifier trapOid, VarBind... varBinds)
            throws IOException {
        SnmpMessage msg = processor.buildInform(sysUpTime, trapOid, varBinds);
        byte[] data = SnmpCodec.encodeMessage(msg);
        InetAddress address = InetAddress.getByName(targetHost);
        DatagramPacket packet = new DatagramPacket(data, data.length, address, targetPort);
        socket.send(packet);
        LOG.debug("Sent InformRequest to {}:{}", targetHost, targetPort);
    }

    @Override
    public void close() {
        running = false;
        if (!socket.isClosed()) {
            socket.close();
        }
        LOG.debug("SNMP agent closed");
    }
}
