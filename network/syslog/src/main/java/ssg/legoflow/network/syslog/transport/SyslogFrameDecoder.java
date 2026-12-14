package ssg.legoflow.network.syslog.transport;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Incremental RFC 6587 TCP-framing parser — the shared core of both
 * transport branches (enforce_dpdf Phase 3.4).
 *
 * <p>The framing method is auto-detected once, from the first byte of the
 * stream: a digit selects <b>octet counting</b> ({@code N<SP>message}),
 * anything else selects <b>non-transparent</b> framing
 * ({@code message<LF>}). Per RFC 6587 the method is fixed for the
 * connection, so the detected mode is kept until {@link #reset()}.
 *
 * <p>Arbitrary chunking is fine — header digits, the length delimiter,
 * and the payload may all be split across {@link #append(ByteBuffer)}
 * calls. The input buffer is consumed (its position advanced) so the
 * manager's TCP read contract (position = consumption) is satisfied.
 *
 * <p>Feed the same state machine from either branch:
 * <ul>
 *   <li>socket branch — {@code TcpCollector} feeds chunked
 *       {@code InputStream} reads;</li>
 *   <li>DP/DF/service branch — {@code SyslogCollectorService} feeds the
 *       selector-thread read events.</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class SyslogFrameDecoder {

    /** Detected framing mode (PENDING before the first byte). */
    enum Mode { PENDING, OCTET_COUNTING, NON_TRANSPARENT }

    private Mode mode = Mode.PENDING;
    /** Octet-counting length digits, up to the space delimiter. */
    private final StringBuilder header = new StringBuilder();
    /** Payload (octet counting) or line (non-transparent) accumulator. */
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    /** Expected octet-counting payload size; -1 while the header is open. */
    private int payloadLength = -1;

    /**
     * Feeds a chunk of stream data and returns the completed message
     * payloads (framing removed; no decoding).
     *
     * @param data the next bytes of the stream; consumed on return
     * @return zero or more completed message payloads
     * @throws IllegalArgumentException on a malformed octet-count header
     */
    public List<byte[]> append(ByteBuffer data) {
        var out = new ArrayList<byte[]>();
        var bytes = new byte[data.remaining()];
        data.get(bytes); // consume — position is the consumption contract
        for (byte b : bytes) {
            process(b & 0xFF, out);
        }
        return out;
    }

    private void process(int b, List<byte[]> out) {
        switch (mode) {
            case PENDING -> {
                if (b >= '0' && b <= '9') {
                    mode = Mode.OCTET_COUNTING;
                    header.append((char) b);
                } else {
                    mode = Mode.NON_TRANSPARENT;
                    body.write(b);
                }
            }
            case OCTET_COUNTING -> {
                if (payloadLength < 0) {
                    // Header still open: digits, then the space delimiter.
                    if (b == ' ') {
                        payloadLength = Integer.parseInt(header.toString());
                        header.setLength(0);
                        if (payloadLength == 0) {
                            // "0<SP>" completes a zero-length frame right at
                            // the delimiter — the payload branch never runs.
                            out.add(body.toByteArray());
                            body.reset();
                            payloadLength = -1;
                        }
                    } else if (b < '0' || b > '9') {
                        throw new IllegalArgumentException(
                                "Malformed octet-count header byte: " + (char) b);
                    } else {
                        header.append((char) b);
                    }
                } else {
                    body.write(b);
                    if (body.size() == payloadLength) {
                        out.add(body.toByteArray());
                        body.reset();
                        payloadLength = -1;
                    }
                }
            }
            case NON_TRANSPARENT -> {
                if (b == '\n') {
                    if (body.size() > 0) {
                        out.add(body.toByteArray());
                    }
                    body.reset();
                } else {
                    body.write(b);
                }
            }
        }
    }

    /**
     * Resets the decoder for a new connection (mode re-detects on the
     * first byte).
     */
    public void reset() {
        mode = Mode.PENDING;
        header.setLength(0);
        body.reset();
        payloadLength = -1;
    }

    /** The framing mode detected so far (PENDING before the first byte). */
    public Mode detectedMode() {
        return mode;
    }
}
