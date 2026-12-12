package ssg.legoflow.ftp.transport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Blocking-socket {@link FtpTransport} (socket branch, enforce_dpdf
 * Phase 4). Wraps a connected {@link Socket} so the FTP protocol core
 * runs on the same transport seam as the service branch:
 * {@code FtpTransport} → the service module's
 * {@code ByteTransportStreamAdapter} → the codec/transfer core.
 *
 * <p>Read contract per {@link ByteTransport}: a read that times out
 * returns -1 with the transport still open (the stream adapter turns
 * that into {@code SocketTimeoutException}); a peer close returns -1
 * with {@link #hasReachedEof()} true.
 *
 * @since 0.3.0
 */
public final class SocketFtpTransport implements FtpTransport {

    private final Socket socket;
    private volatile boolean open = true;
    private volatile boolean eof = false;

    public SocketFtpTransport(Socket socket) {
        this.socket = Objects.requireNonNull(socket, "socket");
    }

    /** Returns the wrapped socket (FTPS upgrade, diagnostics). */
    public Socket socket() {
        return socket;
    }

    @Override
    public void send(ByteBuffer data) {
        try {
            byte[] out = new byte[data.remaining()];
            data.get(out);
            socket.getOutputStream().write(out);
            socket.getOutputStream().flush();
        } catch (IOException e) {
            open = false;
            throw new UncheckedIOException("FTP control send failed", e);
        }
    }

    @Override
    public int receiveWithTimeout(ByteBuffer buffer, long timeout, TimeUnit unit) {
        if (!open) {
            return -1;
        }
        try {
            socket.setSoTimeout((int) Math.max(1, unit.toMillis(timeout)));
            byte[] in = new byte[buffer.remaining()];
            int n = socket.getInputStream().read(in);
            if (n < 0) {
                eof = true;
                return -1;
            }
            if (n > 0) {
                buffer.put(in, 0, n);
            }
            return n;
        } catch (SocketTimeoutException e) {
            // Timed out, transport still open — the adapter distinguishes
            // via isOpen()/hasReachedEof().
            return -1;
        } catch (IOException e) {
            open = false;
            throw new UncheckedIOException("FTP control read failed", e);
        }
    }

    @Override
    public void close() {
        open = false;
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing is best-effort; the failure is already surfaced by the read path
        }
    }

    @Override
    public boolean isOpen() {
        return open && !socket.isClosed();
    }

    @Override
    public boolean hasReachedEof() {
        return eof;
    }

    @Override
    public InetAddress localAddress() {
        return socket.getLocalAddress();
    }

    @Override
    public InetAddress remoteAddress() {
        return socket.getInetAddress();
    }
}
