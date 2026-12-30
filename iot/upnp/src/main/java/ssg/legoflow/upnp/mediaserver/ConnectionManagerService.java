package ssg.legoflow.upnp.mediaserver;

import ssg.legoflow.upnp.device.ActionDescription;
import ssg.legoflow.upnp.device.ArgumentDescription;
import ssg.legoflow.upnp.device.ScpdDocument;
import ssg.legoflow.upnp.device.StateVariableDescription;
import ssg.legoflow.upnp.dlna.DlnaProtocolInfo;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
/**
 * UPnP ConnectionManager:1 service implementation.
 *
 * <p>Manages connection information and protocol capabilities for UPnP AV devices.
 * Media servers advertise their source protocols; media renderers advertise their
 * sink protocols.
 *
 * @since 0.1.0
 */
public class ConnectionManagerService {

    /** UPnP service type for ConnectionManager:1. */
    public static final String SERVICE_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1";

    /** UPnP service ID for ConnectionManager. */
    public static final String SERVICE_ID = "urn:upnp-org:serviceId:ConnectionManager";

    /**
     * Connection information record.
     *
     * @param connectionId the connection identifier
     * @param rcsId        the RenderingControl service instance ID
     * @param avTransportId the AVTransport service instance ID
     * @param protocolInfo the protocol info for this connection
     * @param peerConnectionManager the peer connection manager URI
     * @param peerConnectionId the peer connection ID
     * @param direction the direction ("Input" or "Output")
     * @param status the connection status ("OK", "ContentFormatMismatch", "InsufficientBandwidth", "Unknown")
     * @since 0.1.0
     */
    public record ConnectionInfo(
            int connectionId,
            int rcsId,
            int avTransportId,
            DlnaProtocolInfo protocolInfo,
            String peerConnectionManager,
            int peerConnectionId,
            String direction,
            String status
    ) {
    }

    private final List<DlnaProtocolInfo> sourceProtocols = new CopyOnWriteArrayList<>();
    private final List<DlnaProtocolInfo> sinkProtocols = new CopyOnWriteArrayList<>();
    private final List<ConnectionInfo> connections = new CopyOnWriteArrayList<>();

    /**
     * Creates a new ConnectionManager service.
     *
     * @since 0.1.0
     */
    public ConnectionManagerService() {
    }

    /**
     * Returns the source and sink protocol info strings.
     *
     * @return a two-element array: [sourceProtocols, sinkProtocols] as comma-separated strings
     * @since 0.1.0
     */
    public String[] getProtocolInfo() {
        return new String[]{
                formatProtocolInfoList(sourceProtocols),
                formatProtocolInfoList(sinkProtocols)
        };
    }

    /**
     * Returns the source protocol info list.
     *
     * @return unmodifiable list of source protocols
     * @since 0.1.0
     */
    public List<DlnaProtocolInfo> getSourceProtocols() {
        return Collections.unmodifiableList(sourceProtocols);
    }

    /**
     * Returns the sink protocol info list.
     *
     * @return unmodifiable list of sink protocols
     * @since 0.1.0
     */
    public List<DlnaProtocolInfo> getSinkProtocols() {
        return Collections.unmodifiableList(sinkProtocols);
    }

    /**
     * Adds a source protocol (media server output capability).
     *
     * @param protocolInfo the protocol info to add
     * @since 0.1.0
     */
    public void addSourceProtocol(DlnaProtocolInfo protocolInfo) {
        Objects.requireNonNull(protocolInfo, "protocolInfo must not be null");
        sourceProtocols.add(protocolInfo);
    }

    /**
     * Adds a sink protocol (media renderer input capability).
     *
     * @param protocolInfo the protocol info to add
     * @since 0.1.0
     */
    public void addSinkProtocol(DlnaProtocolInfo protocolInfo) {
        Objects.requireNonNull(protocolInfo, "protocolInfo must not be null");
        sinkProtocols.add(protocolInfo);
    }

    /**
     * Returns the current connection IDs as a comma-separated string.
     *
     * @return the connection IDs string
     * @since 0.1.0
     */
    public String getCurrentConnectionIDs() {
        if (connections.isEmpty()) {
            return "0";
        }
        var sb = new StringBuilder();
        for (int i = 0; i < connections.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(connections.get(i).connectionId());
        }
        return sb.toString();
    }

    /**
     * Returns connection info for the specified connection ID.
     *
     * @param connectionId the connection ID
     * @return the connection info
     * @throws IllegalArgumentException if the connection ID is not found
     * @since 0.1.0
     */
    public ConnectionInfo getCurrentConnectionInfo(int connectionId) {
        for (ConnectionInfo info : connections) {
            if (info.connectionId() == connectionId) {
                return info;
            }
        }
        // Default connection 0
        if (connectionId == 0) {
            return new ConnectionInfo(0, -1, -1, null, "", -1, "Output", "OK");
        }
        throw new IllegalArgumentException("Unknown connection ID: " + connectionId);
    }

    /**
     * Prepares a new connection for the specified remote protocol info.
     *
     * <p>Validates that the remote protocol info is compatible with this device's
     * supported protocols for the given direction. If compatible, creates a new
     * connection and returns its info.
     *
     * @param remoteProtocolInfo    the protocol info of the remote device
     * @param peerConnectionManager the peer connection manager service URI
     * @param peerConnectionId      the peer connection ID
     * @param direction             the connection direction ("Input" or "Output")
     * @return the new connection info
     * @throws IllegalArgumentException if the protocol is incompatible
     * @since 0.1.0
     */
    public ConnectionInfo prepareForConnection(DlnaProtocolInfo remoteProtocolInfo,
                                               String peerConnectionManager,
                                               int peerConnectionId,
                                               String direction) {
        List<DlnaProtocolInfo> protocols = "Output".equals(direction) ? sourceProtocols : sinkProtocols;
        boolean compatible = protocols.stream()
                .anyMatch(p -> p.isCompatibleWith(remoteProtocolInfo));
        if (!compatible && !protocols.isEmpty()) {
            throw new IllegalArgumentException("Incompatible protocol: " + remoteProtocolInfo
                    + " (supported: " + formatProtocolInfoList(protocols) + ")");
        }
        int connectionId = connections.size() + 1;
        var info = new ConnectionInfo(
                connectionId, 0, 0, remoteProtocolInfo,
                peerConnectionManager, peerConnectionId, direction, "OK");
        connections.add(info);
        return info;
    }

    /**
     * Completes and removes a connection by its ID.
     *
     * @param connectionId the connection ID to complete
     * @since 0.1.0
     */
    public void connectionComplete(int connectionId) {
        connections.removeIf(c -> c.connectionId() == connectionId);
    }

    /**
     * The SCPD model — the single source of truth for the service's SCPD
     * wire document: the generated XML is its serialization
     * ({@link ScpdDocument#toXml()}) and the CP side parses the served
     * document back into this same model ({@link ScpdDocument#parseXml(String)}).
     *
     * <p>The argument names are the SPEC's names (ConnectionManager v1.0.1
     * §2.4, pinned in doc/specs): GetProtocolInfo's OUT arguments are named
     * {@code Source}/{@code Sink} (§2.4.1.1, Table 4 — the related state
     * variables are SourceProtocolInfo/SinkProtocolInfo), and the
     * ConnectionManager handler's response keys must match them.
     *
     * @since 0.1.0
     */
    public static final ScpdDocument SCPD = new ScpdDocument(List.of(
            new ActionDescription("GetProtocolInfo", List.of(
                    new ArgumentDescription("Source", ArgumentDescription.DIRECTION_OUT, "SourceProtocolInfo"),
                    new ArgumentDescription("Sink", ArgumentDescription.DIRECTION_OUT, "SinkProtocolInfo"))),
            new ActionDescription("GetCurrentConnectionIDs", List.of(
                    new ArgumentDescription("ConnectionIDs", ArgumentDescription.DIRECTION_OUT, "CurrentConnectionIDs"))),
            new ActionDescription("GetCurrentConnectionInfo", List.of(
                    new ArgumentDescription("ConnectionID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_ConnectionID"),
                    new ArgumentDescription("RcsID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_RcsID"),
                    new ArgumentDescription("AVTransportID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_AVTransportID"),
                    new ArgumentDescription("ProtocolInfo", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_ProtocolInfo"),
                    new ArgumentDescription("PeerConnectionManager", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_ConnectionManager"),
                    new ArgumentDescription("PeerConnectionID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_ConnectionID"),
                    new ArgumentDescription("Direction", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_Direction"),
                    new ArgumentDescription("Status", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_ConnectionStatus"))),
            new ActionDescription("PrepareForConnection", List.of(
                    new ArgumentDescription("RemoteProtocolInfo", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_ProtocolInfo"),
                    new ArgumentDescription("PeerConnectionManager", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_ConnectionManager"),
                    new ArgumentDescription("PeerConnectionID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_ConnectionID"),
                    new ArgumentDescription("Direction", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_Direction"),
                    new ArgumentDescription("ConnectionID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_ConnectionID"),
                    new ArgumentDescription("AVTransportID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_AVTransportID"),
                    new ArgumentDescription("RcsID", ArgumentDescription.DIRECTION_OUT, "A_ARG_TYPE_RcsID"))),
            new ActionDescription("ConnectionComplete", List.of(
                    new ArgumentDescription("ConnectionID", ArgumentDescription.DIRECTION_IN, "A_ARG_TYPE_ConnectionID")))),
            List.of(
                    StateVariableDescription.of("SourceProtocolInfo", "string", true),
                    StateVariableDescription.of("SinkProtocolInfo", "string", true),
                    StateVariableDescription.of("CurrentConnectionIDs", "string", true),
                    new StateVariableDescription("A_ARG_TYPE_ConnectionStatus", "string", false, null,
                            List.of("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown"),
                            null, null, null),
                    StateVariableDescription.of("A_ARG_TYPE_ConnectionManager", "string", false),
                    new StateVariableDescription("A_ARG_TYPE_Direction", "string", false, null,
                            List.of("Input", "Output"), null, null, null),
                    StateVariableDescription.of("A_ARG_TYPE_ProtocolInfo", "string", false),
                    StateVariableDescription.of("A_ARG_TYPE_ConnectionID", "i4", false),
                    StateVariableDescription.of("A_ARG_TYPE_AVTransportID", "i4", false),
                    StateVariableDescription.of("A_ARG_TYPE_RcsID", "i4", false)));

    /**
     * Generates the SCPD XML for this service from {@link #SCPD}.
     *
     * @return the SCPD XML string
     * @since 0.1.0
     */
    public String generateScpd() {
        return SCPD.toXml();
    }

    private String formatProtocolInfoList(List<DlnaProtocolInfo> protocols) {
        var sb = new StringBuilder();
        for (int i = 0; i < protocols.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(protocols.get(i).toString());
        }
        return sb.toString();
    }
}
