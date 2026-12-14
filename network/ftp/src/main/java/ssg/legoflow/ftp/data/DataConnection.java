package ssg.legoflow.ftp.data;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Transport-agnostic FTP data connection (enforce_dpdf Phase 4).
 *
 * <p>FTP uses a separate TCP connection for each data transfer. The data
 * connection can be established in active mode (server connects to client)
 * or passive mode (client connects to server). This interface is the seam
 * between the protocol core and a transport branch: the socket branch
 * implements it with raw sockets, the service branch with manager-driven
 * {@code DataChannel}s (WIP.md Phase 4 dual-channel mapping), and tests
 * with in-memory pairs.
 *
 * <p><b>Listener-side lifecycle:</b> a connection that listens (passive
 * server, active client) binds its listener in the constructor —
 * {@link #localPort()} is valid immediately, so the port can be advertised
 * (PASV/EPSV reply, PORT argument) before the peer connects.
 * {@link #open()} then blocks until the peer connects (accept).
 *
 * <p><b>Connect-side lifecycle:</b> a connection that connects (passive
 * client, active server) binds nothing; {@link #open()} blocks until the
 * connection is established (connect).
 *
 * @since 0.1.0
 */
public interface DataConnection extends AutoCloseable {

    /**
     * Waits for the peer: connects (connect side) or accepts (listener side).
     *
     * @throws IOException if the connection cannot be established
     */
    void open() throws IOException;

    /**
     * Returns the local port. Listener side: the port the peer must connect
     * to, valid from construction (bound). Connect side: the peer's port.
     *
     * @return the port
     */
    int localPort();

    /**
     * Returns an input stream for reading data from the connection.
     *
     * @return the input stream
     * @throws IOException if the connection is not open or an I/O error occurs
     */
    InputStream getInputStream() throws IOException;

    /**
     * Returns an output stream for writing data to the connection.
     *
     * @return the output stream
     * @throws IOException if the connection is not open or an I/O error occurs
     */
    OutputStream getOutputStream() throws IOException;

    /**
     * Returns {@code true} if the data connection is currently open.
     *
     * @return true if open
     */
    boolean isOpen();

    /**
     * Closes the data connection (and its listener, if any) and releases
     * resources. Idempotent.
     *
     * @throws IOException if an I/O error occurs during close
     */
    @Override
    void close() throws IOException;
}
