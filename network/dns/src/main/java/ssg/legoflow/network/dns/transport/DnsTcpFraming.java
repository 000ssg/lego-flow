package ssg.legoflow.network.dns.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * DNS-over-TCP 2-byte big-endian length-prefix framing (RFC 1035,
 * Section 4.2.2) — one request/response exchange per connection.
 *
 * <p>Shared by both transport branches so they frame identically: the
 * socket branch ({@link TcpTransport}) passes the connected socket's
 * streams, the DP/DF/service branch passes the pipeline transport's
 * stream view.
 *
 * @since 0.3.0
 */
public final class DnsTcpFraming {

    private DnsTcpFraming() {}

    /**
     * Writes the length-prefixed query and reads one length-prefixed
     * response on the same streams.
     *
     * @param in    the stream to read the response from
     * @param out   the stream to write the query to
     * @param query the encoded query message
     * @return the encoded response message (without the length prefix)
     * @throws IOException if the connection closes before a full response
     * @since 0.3.0
     */
    public static byte[] exchange(InputStream in, OutputStream out, byte[] query) throws IOException {
        write(out, query);
        return read(in);
    }

    /**
     * Reads one length-prefixed message from the stream.
     *
     * @param in the stream to read from
     * @return the message bytes (without the length prefix)
     * @throws IOException if the connection closes before a full message
     * @since 0.3.0
     */
    public static byte[] read(InputStream in) throws IOException {
        int hi = in.read();
        int lo = in.read();
        if (hi < 0 || lo < 0) {
            throw new IOException("Connection closed before message length");
        }
        int len = (hi << 8) | lo;
        byte[] message = in.readNBytes(len);
        if (message.length < len) {
            throw new IOException("Truncated DNS-over-TCP message: expected "
                    + len + ", got " + message.length);
        }
        return message;
    }

    /**
     * Writes a length-prefixed message to the stream.
     *
     * @param out     the stream to write to
     * @param message the message bytes
     * @throws IOException on write failure
     * @since 0.3.0
     */
    public static void write(OutputStream out, byte[] message) throws IOException {
        out.write((message.length >> 8) & 0xFF);
        out.write(message.length & 0xFF);
        out.write(message);
        out.flush();
    }
}
