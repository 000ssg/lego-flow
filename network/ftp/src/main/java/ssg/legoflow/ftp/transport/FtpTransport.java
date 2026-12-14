package ssg.legoflow.ftp.transport;

import ssg.legoflow.service.channel.ByteTransport;

import java.net.InetAddress;

/**
 * Byte-level transport SPI for the FTP protocol.
 *
 * <p>The control channel of one FTP session is one {@code FtpTransport};
 * the protocol core runs on the streams produced by the service module's
 * {@code ByteTransportStreamAdapter} (shared — the module's own duplicate
 * adapter with the broken read contract was removed in enforce_dpdf 4.2).
 * Data channels go through the {@code DataConnectionSource} seam instead
 * (one per transfer, WIP.md Phase 4 dual-channel mapping).
 *
 * @since 0.3.0
 */
public interface FtpTransport extends ByteTransport {

    /**
     * Returns the local address of the control channel. The client
     * advertises it in the PORT argument (active mode); the server
     * advertises it in the PASV/EPSV reply (passive mode).
     *
     * @return the local address
     */
    InetAddress localAddress();

    /**
     * Returns the remote address of the control channel. The client uses
     * it as the data address for EPSV (which carries no address).
     *
     * @return the remote address
     */
    InetAddress remoteAddress();
}
