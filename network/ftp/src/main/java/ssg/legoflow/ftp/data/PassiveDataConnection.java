package ssg.legoflow.ftp.data;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
/**
 * Passive mode FTP data connection.
 *
 * <p>In passive mode (PASV/EPSV), the server opens a listening port and
 * communicates it to the client. The client then connects to that port.
 *
 * <p>On the server side, the listener is bound in the constructor —
 * {@link #localPort()} is valid immediately so the port can be advertised
 * in the PASV/EPSV reply before the client connects; {@link #open()} then
 * blocks until the client connects (accept). On the client side,
 * {@link #open()} connects to the server's specified address/port.
 *
 * @since 0.1.0
 */
public final class PassiveDataConnection implements DataConnection {

    private static final Logger LOG = LoggerFactory.getLogger(PassiveDataConnection.class);

    private static final long ACCEPT_TIMEOUT_MS = 30_000;
    private static final long CONNECT_TIMEOUT_MS = 10_000;
    /**
     * Bounded data-read cap (D-47, D-38 30 s scale): a silent or dead peer
     * fails the transfer with {@link java.net.SocketTimeoutException} at the
     * cap instead of pinning the calling thread in an unbounded socket read
     * (CI run 132357596061: a server that died mid-GET left the socket open
     * and the client's read blocked 40 min, killing the whole build job).
     * Per-read inactivity cap — a long transfer that keeps flowing never
     * trips it.
     */
    public static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    private final InetAddress address;
    private final int port;
    private final boolean serverSide;
    private final int readTimeoutMs;
    private volatile Socket socket;
    private volatile ServerSocket serverSocket;

    /**
     * Creates a passive data connection.
     *
     * @param address    the address (server's bind address for server side, server's address for client side)
     * @param port       the port (0 for ephemeral on server side, server's data port on client side)
     * @param serverSide {@code true} if this is the server side (listens for client),
     *                   {@code false} if client side (connects to server)
     * @throws java.io.UncheckedIOException if the server-side listener cannot be bound
     */
    public PassiveDataConnection(InetAddress address, int port, boolean serverSide) {
        this(address, port, serverSide, DEFAULT_READ_TIMEOUT_MS);
    }

    /**
     * Creates a passive data connection with a custom data-read cap.
     *
     * @param address       the address (server's bind address for server side, server's address for client side)
     * @param port          the port (0 for ephemeral on server side, server's data port on client side)
     * @param serverSide    {@code true} if this is the server side (listens for client),
     *                      {@code false} if client side (connects to server)
     * @param readTimeoutMs cap on a silent data read/write (D-47); must be positive
     * @throws java.io.UncheckedIOException if the server-side listener cannot be bound
     */
    public PassiveDataConnection(InetAddress address, int port, boolean serverSide, int readTimeoutMs) {
        if (readTimeoutMs <= 0) {
            throw new IllegalArgumentException("readTimeoutMs must be positive: " + readTimeoutMs);
        }
        this.address = Objects.requireNonNull(address, "address");
        this.port = port;
        this.serverSide = serverSide;
        this.readTimeoutMs = readTimeoutMs;
        if (serverSide) {
            // Listener binds at construction: localPort() must be available
            // before the peer connects (the PASV reply carries it).
            try {
                serverSocket = new ServerSocket(port, 1, address);
                serverSocket.setSoTimeout((int) ACCEPT_TIMEOUT_MS);
                LOG.debug("Passive mode: server listening on {}:{}",
                        address.getHostAddress(), serverSocket.getLocalPort());
            } catch (IOException e) {
                throw new java.io.UncheckedIOException("Cannot bind passive data listener", e);
            }
        }
    }

    @Override
    public void open() throws IOException {
        if (serverSide) {
            if (serverSocket == null) {
                throw new IOException("Server socket not initialized");
            }
            socket = serverSocket.accept();
            LOG.debug("Passive mode: client connected from {}", socket.getRemoteSocketAddress());
        } else {
            // Client connects to the server's passive port
            socket = new Socket();
            socket.connect(new InetSocketAddress(address, port), (int) CONNECT_TIMEOUT_MS);
            LOG.debug("Passive mode: client connected to server at {}:{}", address.getHostAddress(), port);
        }
        // Bounded data path (D-47): the accepted/connected socket has NO read
        // timeout of its own — a peer that dies mid-transfer (socket left
        // open) would otherwise pin the transfer thread in an unbounded
        // native read.
        socket.setSoTimeout(readTimeoutMs);
    }

    @Override
    public int localPort() {
        if (serverSide && serverSocket != null) {
            return serverSocket.getLocalPort();
        }
        return port;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        ensureOpen();
        return socket.getInputStream();
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        ensureOpen();
        return socket.getOutputStream();
    }

    @Override
    public boolean isOpen() {
        return socket != null && !socket.isClosed();
    }

    /**
     * Returns the address for this connection.
     *
     * @return the address
     */
    public InetAddress getAddress() {
        return address;
    }

    @Override
    public void close() throws IOException {
        if (socket != null) {
            socket.close();
        }
        if (serverSocket != null) {
            serverSocket.close();
        }
    }

    private void ensureOpen() throws IOException {
        if (!isOpen()) {
            throw new IOException("Data connection is not open");
        }
    }

    /**
     * Parses a PASV reply to extract the address and port.
     *
     * <p>Reply format: {@code 227 Entering Passive Mode (h1,h2,h3,h4,p1,p2).}
     *
     * @param reply the PASV reply text
     * @return a two-element array: [InetAddress, port as Integer]
     * @throws IOException if the reply cannot be parsed
     */
    public static Object[] parsePasvReply(String reply) throws IOException {
        int start = reply.indexOf('(');
        int end = reply.indexOf(')');
        if (start < 0 || end < 0 || end <= start) {
            throw new IOException("Invalid PASV reply: " + reply);
        }
        return ActiveDataConnection.parsePortArgument(reply.substring(start + 1, end));
    }

    /**
     * Formats a PASV reply argument: {@code (h1,h2,h3,h4,p1,p2)}.
     *
     * @param address the server address
     * @param port    the data port
     * @return the formatted PASV argument including parentheses
     */
    public static String formatPasvReply(InetAddress address, int port) {
        return "(" + ActiveDataConnection.formatPortArgument(address, port) + ")";
    }

    /**
     * Parses an EPSV reply to extract the port.
     *
     * <p>Reply format: {@code 229 Entering Extended Passive Mode (|||port|)}
     *
     * @param reply the EPSV reply text
     * @return the data port
     * @throws IOException if the reply cannot be parsed
     */
    public static int parseEpsvReply(String reply) throws IOException {
        int start = reply.indexOf("|||");
        int end = reply.indexOf("|", start + 3);
        if (start < 0 || end < 0) {
            throw new IOException("Invalid EPSV reply: " + reply);
        }
        try {
            return Integer.parseInt(reply.substring(start + 3, end));
        } catch (NumberFormatException e) {
            throw new IOException("Invalid port in EPSV reply: " + reply, e);
        }
    }
}
