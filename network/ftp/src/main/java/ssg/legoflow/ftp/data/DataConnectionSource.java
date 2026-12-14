package ssg.legoflow.ftp.data;

import java.io.IOException;
import java.net.InetAddress;

/**
 * Supplies FTP data connections for one transport branch (enforce_dpdf
 * Phase 4 — the dual-channel mapping: the control channel drives the
 * protocol, each transfer opens one of these on demand).
 *
 * <p>Implementations:
 * <ul>
 *   <li>{@link SocketDataConnectionSource} — raw sockets (socket branch);</li>
 *   <li>the service-branch source — manager-driven {@code DataChannel}s
 *       (auxiliary channels on the owner service's pipeline);</li>
 *   <li>in-memory pairs for core tests.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public interface DataConnectionSource {

    /**
     * Client, passive mode: a connection that will connect to the server's
     * advertised address/port (from the PASV/EPSV reply).
     *
     * @param serverAddress the server's data address
     * @param port          the server's data port
     * @return the data connection
     * @throws IOException if the connection cannot be created
     */
    DataConnection passiveClient(InetAddress serverAddress, int port) throws IOException;

    /**
     * Client, active mode: a listener bound in the constructor; advertise
     * {@code localPort()} in the PORT argument, then {@link #open()}.
     *
     * @param localAddress the local address to bind (ephemeral port)
     * @return the data connection
     * @throws IOException if the listener cannot be bound
     */
    DataConnection activeClient(InetAddress localAddress) throws IOException;

    /**
     * Server, passive mode: a listener bound in the constructor; advertise
     * {@code localPort()} in the PASV/EPSV reply, then {@link #open()} when
     * the transfer starts.
     *
     * @param localAddress the local address to bind
     * @param port         the port to bind (0 for ephemeral)
     * @return the data connection
     * @throws IOException if the listener cannot be bound
     */
    DataConnection passiveServer(InetAddress localAddress, int port) throws IOException;

    /**
     * Server, active mode: a connection that will connect to the client's
     * advertised address/port (from the PORT/EPRT argument).
     *
     * @param clientAddress the client's data address
     * @param port          the client's data port
     * @return the data connection
     * @throws IOException if the connection cannot be created
     */
    DataConnection activeServer(InetAddress clientAddress, int port) throws IOException;
}
