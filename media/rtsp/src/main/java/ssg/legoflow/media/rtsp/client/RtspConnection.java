package ssg.legoflow.media.rtsp.client;

import ssg.legoflow.media.rtsp.protocol.RtspCodec;
import ssg.legoflow.media.rtsp.protocol.RtspRequest;
import ssg.legoflow.media.rtsp.protocol.RtspResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;

/**
 * Socket-branch RTSP connection — manages a single TCP connection to a real
 * RTSP server and performs request/response exchanges over it.
 *
 * <p>Companion of the service branch ({@code RtspClientService} + channel
 * handlers): this class owns the socket, the same way {@code SmtpConnection}
 * owns the SMTP socket. The read path feeds raw chunks into the
 * stream-oriented {@link RtspCodec} instance, which handles TCP reassembly
 * (header/body boundaries, pipelined remainders).
 *
 * <p>The address is connected via {@link InetSocketAddress}
 * ({@code new InetSocketAddress(host, port)} — on JDK 25 this always
 * creates an unresolved address; the IP-literal/hostname family is fixed
 * at {@code Socket.connect} time). A dual-stack socket is never created,
 * so single-stack loopback traffic keeps working on Darwin (the CoAP
 * D-13b finding).
 *
 * <p>Usage:
 * <pre>{@code
 * var connection = new RtspConnection("127.0.0.1", 8554,
 *         Duration.ofSeconds(10), Duration.ofSeconds(10));
 * var client = new RtspClient("rtsp://127.0.0.1:8554/testsrc", connection);
 * var sdp = client.describe();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class RtspConnection implements AutoCloseable {

    private static final int READ_CHUNK_SIZE = 8192;

    private final Socket socket;
    private final OutputStream out;
    private final InputStream in;
    private final RtspCodec codec = new RtspCodec();
    private volatile boolean closed;

    /**
     * Opens a TCP connection to the given RTSP server.
     *
     * @param host           the server host (IP literal or hostname)
     * @param port           the server port
     * @param connectTimeout the TCP connect timeout
     * @param readTimeout    the per-read timeout (response soTimeout)
     * @throws IOException if the connection cannot be established
     */
    public RtspConnection(String host, int port, Duration connectTimeout, Duration readTimeout)
            throws IOException {
        InetSocketAddress address = new InetSocketAddress(host, port);
        this.socket = new Socket();
        socket.connect(address, (int) connectTimeout.toMillis());
        socket.setSoTimeout((int) readTimeout.toMillis());
        socket.setTcpNoDelay(true);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /**
     * Sends an encoded RTSP request.
     *
     * @param request the request to send
     * @throws IOException if the write fails or the connection is closed
     */
    public void send(RtspRequest request) throws IOException {
        ensureOpen();
        synchronized (this) {
            out.write(RtspCodec.encodeRequest(request));
            out.flush();
        }
    }

    /**
     * Reads the next RTSP response, blocking until a complete message has
     * been reassembled by the stream codec.
     *
     * @return the decoded response
     * @throws IOException on read failure, timeout, or a closed connection
     */
    public RtspResponse receive() throws IOException {
        ensureOpen();
        byte[] chunk = new byte[READ_CHUNK_SIZE];
        while (true) {
            int n = in.read(chunk);
            if (n < 0) {
                throw new IOException("RTSP connection closed while waiting for a response");
            }
            RtspResponse response = codec.feedResponseData(ByteBuffer.wrap(chunk, 0, n));
            if (response != null) {
                return response;
            }
        }
    }

    /**
     * The local socket address.
     */
    public InetSocketAddress localAddress() {
        return (InetSocketAddress) socket.getLocalSocketAddress();
    }

    /**
     * The remote (server) address.
     */
    public InetSocketAddress remoteAddress() {
        return (InetSocketAddress) socket.getRemoteSocketAddress();
    }

    /**
     * @return true if the socket is open and the connection not closed
     */
    public boolean isOpen() {
        return !closed && socket.isConnected() && !socket.isClosed();
    }

    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing a closed socket
        }
    }

    private void ensureOpen() throws IOException {
        if (closed || !socket.isConnected()) {
            throw new IOException("RTSP connection is closed");
        }
    }
}
