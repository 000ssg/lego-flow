package ssg.legoflow.network.modbus.client;

import ssg.legoflow.network.modbus.protocol.*;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * Low-level Modbus TCP connection for sending/receiving frames.
 *
 * <p>Stream-based by construction (enforce_dpdf Phase 7): the frame
 * codec reads and writes {@code java.io} streams, and this class only
 * owns the byte source. The socket branch passes a {@link Socket}
 * (bounded connect); the DP/DF/service branch passes the service
 * module's {@code ByteTransportStreamAdapter} streams over a
 * manager-driven channel — the same seam the socket branch uses,
 * only the byte source differs.
 *
 * @since 0.1.0
 */
public final class ModbusConnection implements AutoCloseable {

    /** Bounded connect budget for the socket entry point. */
    public static final int CONNECT_TIMEOUT_MS = 5_000;

    private final Socket socket;
    private final AutoCloseable closeable;
    private final InputStream in;
    private final OutputStream out;
    private final AtomicInteger transactionCounter = new AtomicInteger(0);
    private volatile boolean closed;

    /**
     * Creates a connection to the given host and port.
     *
     * @param host the server hostname
     * @param port the server port
     * @throws IOException if connection fails
     */
    public ModbusConnection(String host, int port) throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        this.socket = socket;
        this.closeable = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /**
     * Creates a connection over existing streams (the shared seam both
     * transport branches use).
     *
     * @param in        the inbound stream (server responses)
     * @param out       the outbound stream (client requests)
     * @param closeable the resource to release on {@link #close()}
     *                  (the socket, or the stream-adapter view)
     */
    public ModbusConnection(InputStream in, OutputStream out, AutoCloseable closeable) {
        this.socket = null;
        this.in = in;
        this.out = out;
        this.closeable = closeable;
    }

    /**
     * Sends a request PDU and returns the response frame.
     *
     * @param unitId the unit ID
     * @param pdu    the request PDU
     * @return the response frame
     * @throws IOException     if communication fails
     * @throws ModbusException if the response is an exception
     */
    public ModbusFrame sendRequest(int unitId, byte[] pdu) throws IOException {
        int txId = transactionCounter.incrementAndGet() & 0xFFFF;
        var header = MbapHeader.request(txId, unitId, pdu.length);
        var request = new ModbusFrame(header, pdu);
        ModbusCodec.write(request, out);

        ModbusFrame response = ModbusCodec.read(in);

        if (response.isException()) {
            byte[] data = response.data();
            int exCode = data.length > 0 ? data[0] & 0xFF : 0;
            throw new ModbusException(
                    ModbusException.ExceptionCode.of(exCode),
                    "Modbus exception: " + ModbusException.ExceptionCode.of(exCode));
        }

        return response;
    }

    /**
     * Returns whether the connection is open.
     *
     * @return true if connected
     */
    public boolean isConnected() {
        if (closed) {
            return false;
        }
        return socket == null || (!socket.isClosed() && socket.isConnected());
    }

    @Override
    public void close() throws IOException {
        closed = true;
        try {
            closeable.close();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Error closing Modbus connection", e);
        }
    }
}
