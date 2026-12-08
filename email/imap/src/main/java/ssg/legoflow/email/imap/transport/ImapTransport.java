package ssg.legoflow.email.imap.transport;

import ssg.legoflow.service.channel.ByteTransport;

/**
 * Byte-level transport SPI for the IMAP protocol.
 *
 * <p>Implementations provide the actual mechanism for sending and receiving raw bytes
 * (e.g. TCP sockets, in-memory queues, WebSocket). The invariant protocol core uses
 * this interface for all I/O, enabling transport-agnostic protocol logic.
 *
 * @since 0.3.0
 */
public interface ImapTransport extends ByteTransport {

    /**
     * Adjusts the silence bound for reads (enforce_dpdf Phase 13, the IDLE
     * accommodation): a longer cap while the session is in IDLE mode (RFC
     * 2177's wait is legitimately long — the server force-terminates IDLE
     * after 29 min, the client re-issues after its idle timeout), restored
     * to the normal session bound on exit. {@code 0} = unbounded.
     *
     * <p>The default is a no-op; {@link SocketImapTransport} maps it to
     * {@code Socket.setSoTimeout} and
     * {@link ImapTransportStreamAdapter} to its own read-wait cap.
     *
     * @param waitMs the new read-wait cap in milliseconds (0 = unbounded)
     */
    default void setReadWaitMs(long waitMs) {
    }
}
