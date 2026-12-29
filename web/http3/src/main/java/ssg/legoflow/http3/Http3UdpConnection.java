package ssg.legoflow.http3;

import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http3.qpack.QpackDecoder;
import ssg.legoflow.http3.qpack.QpackEncoder;
import ssg.legoflow.http3.quic.QuicUdpEndpoint;
import ssg.legoflow.http3.server.Http3RequestAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live RFC 9114 session over the {@link QuicUdpEndpoint} socket path (C5).
 *
 * <p>Where {@link Http3Connection} runs the HTTP/3 framing over the legacy
 * simulated {@code QuicConnection}/{@code QuicStream} pair, this class runs
 * the SAME framing over the live endpoint's streams: HEADERS + DATA on
 * bidirectional streams, the unidirectional control stream (SETTINGS,
 * GOAWAY), and the two QPACK instruction streams. The byte I/O is
 * {@code endpoint.sendStreamData} out and the endpoint's stream listener in
 * (delivered in order per stream, RFC 9000 §3.1).
 *
 * <p>Stream ID allocation follows RFC 9000 §2.1: client-initiated
 * bidirectional streams are {@code 4k}, server-initiated bidirectional
 * {@code 4k+1}, client-initiated unidirectional {@code 4k+2}, server-initiated
 * unidirectional {@code 4k+3}. Each endpoint opens its three unidirectional
 * streams (control, QPACK encoder, QPACK decoder) in {@link #initialize()}
 * once the handshake completes.</p>
 *
 * <p>QPACK (RFC 9204) is wired live: encoder instructions generated while
 * encoding a section are flushed to the local encoder stream BEFORE the
 * header block that references them, the peer's encoder instructions update
 * the dynamic table as they arrive, and a Section Acknowledgment is sent on
 * the local decoder stream after each decoded header block. Insert Count
 * Increment tracking is not implemented (see doc/COMPLIANCE.md).</p>
 *
 * <p>Threading: the stream listener and the handshake-complete callback fire
 * on the endpoint's feeding thread; {@code sendRequest} runs on the caller's
 * thread. Stream buffers are synchronized; all endpoint sends are
 * thread-safe.</p>
 *
 * @since 0.1.0
 */
public final class Http3UdpConnection implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Http3UdpConnection.class);

    /** Unidirectional stream type: control stream (RFC 9114 §6.2.1). */
    public static final long STREAM_TYPE_CONTROL = 0x00;
    /** Unidirectional stream type: QPACK encoder stream (RFC 9204 §3.5). */
    public static final long STREAM_TYPE_QPACK_ENCODER = 0x02;
    /** Unidirectional stream type: QPACK decoder stream (RFC 9204 §4.6). */
    public static final long STREAM_TYPE_QPACK_DECODER = 0x03;

    /**
     * Server-side request dispatch: the connection decodes the request and
     * hands it over; the returned response is serialized back onto the
     * stream by the connection itself.
     */
    @FunctionalInterface
    public interface RequestCallback {
        /**
         * @param streamId the request stream ID
         * @param request  the decoded request
         * @return the response to send, or null to close the stream
         */
        HttpResponse respond(long streamId, HttpRequest request);
    }

    /** The accumulated byte state of one stream (in-order per RFC 9000 §3.1). */
    private static final class StreamBuffer {
        private byte[] acc = new byte[0];
        private int consumed = 0;
        private boolean fin;
        private boolean typeConsumed;

        synchronized void append(byte[] data, boolean fin) {
            if (data.length > 0) {
                var next = new byte[acc.length + data.length];
                System.arraycopy(acc, 0, next, 0, acc.length);
                System.arraycopy(data, 0, next, acc.length, data.length);
                acc = next;
            }
            this.fin |= fin;
        }

        /** The unconsumed tail. */
        synchronized byte[] remaining() {
            var rest = new byte[acc.length - consumed];
            System.arraycopy(acc, consumed, rest, 0, rest.length);
            return rest;
        }

        synchronized void markConsumed(int length) {
            consumed += length;
        }

        synchronized boolean isFinished() {
            return fin;
        }

        /** One-shot: reads the stream-type varint (single byte for 0/2/3). */
        synchronized long takeTypeByteOnce() {
            if (typeConsumed) {
                return -1;
            }
            var rest = remaining();
            if (rest.length == 0) {
                return -2; // not yet
            }
            typeConsumed = true;
            markConsumed(1);
            return rest[0] & 0xFF;
        }
    }

    private final QuicUdpEndpoint endpoint;
    private final boolean client;
    private final QpackEncoder encoder = new QpackEncoder();
    private final QpackDecoder decoder = new QpackDecoder();
    private final Http3FrameCodec frameCodec = new Http3FrameCodec(Http3FrameCodec.Mode.ENCODE);
    private final Http3Settings localSettings = new Http3Settings();
    private final Http3RequestAdapter adapter = new Http3RequestAdapter();

    private final Map<Long, StreamBuffer> openStreams = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<HttpResponse>> responseFutures = new ConcurrentHashMap<>();
    private final AtomicLong nextBidi;
    private final AtomicLong nextUni;

    private volatile long controlStream = -1;
    private volatile long qpackEncoderStream = -1;
    private volatile long qpackDecoderStream = -1;
    private volatile Http3Settings remoteSettings;
    private volatile RequestCallback requestCallback;
    private volatile long goawayLastStreamId = -1;

    /**
     * @param endpoint the completed-handshake QUIC endpoint
     * @param client   true for the client role (allocates 4k/4k+2 stream IDs)
     */
    public Http3UdpConnection(QuicUdpEndpoint endpoint, boolean client) {
        this.endpoint = endpoint;
        this.client = client;
        // RFC 9000 §2.1: client bidi 4k+0 / uni 4k+2; server bidi 4k+1 / uni 4k+3.
        this.nextBidi = new AtomicLong(client ? 0 : 1);
        this.nextUni = new AtomicLong(client ? 2 : 3);
        endpoint.setOnClose(code -> responseFutures.values()
                .forEach(f -> f.completeExceptionally(new IllegalStateException(
                        "QUIC connection closed (code " + code + ") before the response completed"))));
    }

    // ------------------------------------------------------------------
    // Setup
    // ------------------------------------------------------------------

    /**
     * Opens the three unidirectional streams (control with SETTINGS, QPACK
     * encoder, QPACK decoder) — called once the handshake completes.
     * Idempotent in effect (a second call opens nothing new).
     */
    public void initialize() {
        if (controlStream != -1) {
            return;
        }
        controlStream = nextUni.getAndAdd(4);
        qpackEncoderStream = nextUni.getAndAdd(4);
        qpackDecoderStream = nextUni.getAndAdd(4);

        // Control stream: type byte ‖ SETTINGS frame — left open (RFC 9114 §6.2).
        var settingsFrame = frameCodec.encodeFrame(Http3Frame.settings(localSettings.encode()));
        var settings = new byte[1 + settingsFrame.remaining()];
        settings[0] = (byte) STREAM_TYPE_CONTROL;
        settingsFrame.get(settings, 1, settingsFrame.remaining());
        endpoint.sendStreamData(controlStream, settings, false);

        // QPACK instruction streams: type byte only, left open.
        endpoint.sendStreamData(qpackEncoderStream, new byte[]{(byte) STREAM_TYPE_QPACK_ENCODER}, false);
        endpoint.sendStreamData(qpackDecoderStream, new byte[]{(byte) STREAM_TYPE_QPACK_DECODER}, false);
        LOG.debug("HTTP/3 session initialized: control {}, qpack enc {}, qpack dec {}",
                controlStream, qpackEncoderStream, qpackDecoderStream);
    }

    /** Sets the server-side request dispatch (client connections leave this null). */
    public void setRequestCallback(RequestCallback callback) {
        this.requestCallback = callback;
    }

    // ------------------------------------------------------------------
    // Send path
    // ------------------------------------------------------------------

    /**
     * Sends a request on a new client bidirectional stream and returns a
     * future for the response (completed when the response stream finishes).
     *
     * @param headers the request header fields (pseudo-headers included)
     * @param body    the request body, or null / empty for a bodyless request
     * @return the response future
     */
    public CompletableFuture<HttpResponse> sendRequest(List<Map.Entry<String, String>> headers,
            byte[] body) {
        var streamId = nextBidi.getAndAdd(4);
        var future = new CompletableFuture<HttpResponse>();
        responseFutures.put(streamId, future);
        sendHeadersAndBody(streamId, headers, body, true);
        return future;
    }

    /**
     * Sends a response on the given request stream (server role).
     *
     * @param streamId the request stream to answer
     * @param headers  the response header fields (pseudo-headers included)
     * @param body     the response body, or null / empty
     */
    public void sendResponse(long streamId, List<Map.Entry<String, String>> headers, byte[] body) {
        sendHeadersAndBody(streamId, headers, body, true);
    }

    /** Sends HEADERS (‖ DATA) with FIN on the given stream. */
    private void sendHeadersAndBody(long streamId, List<Map.Entry<String, String>> headers,
            byte[] body, boolean fin) {
        var block = encoder.encode(headers);
        var instructions = encoder.drainEncoderInstructions();
        if (instructions.remaining() > 0) {
            // The instructions reference the dynamic entries of the section
            // below — they MUST precede it on the encoder stream.
            endpoint.sendStreamData(qpackEncoderStream, instructions.array(), false);
        }
        var frames = new java.io.ByteArrayOutputStream();
        writeTo(frames, frameCodec.encodeFrame(Http3Frame.headers(block)));
        if (body != null && body.length > 0) {
            writeTo(frames, frameCodec.encodeFrame(Http3Frame.data(ByteBuffer.wrap(body))));
        }
        endpoint.sendStreamData(streamId, frames.toByteArray(), fin);
    }

    /** Sends a GOAWAY frame on the control stream (RFC 9114 §7.2.1). */
    public void sendGoaway(long lastStreamId) {
        if (controlStream == -1) {
            return;
        }
        var idBuf = java.nio.ByteBuffer.allocate(8);
        Http3FrameCodec.encodeVarInt(idBuf, lastStreamId);
        idBuf.flip();
        endpoint.sendStreamData(controlStream,
                frameCodec.encodeFrame(Http3Frame.goaway(idBuf)).array(), false);
    }

    // ------------------------------------------------------------------
    // Receive path (the endpoint's stream listener)
    // ------------------------------------------------------------------

    /**
     * In-order stream data from the endpoint. Bidirectional streams are
     * parsed on FIN; unidirectional streams are parsed incrementally
     * (the peer keeps them open).
     */
    public void onStreamData(long streamId, long offset, byte[] data, boolean fin) {
        var buf = openStreams.computeIfAbsent(streamId, id -> new StreamBuffer());
        buf.append(data, fin);
        long kind = streamId & 3;
        if (kind == 2 || kind == 3) {
            handleUnidirectional(streamId, buf);
        } else if (kind == 0 && buf.isFinished()) {
            handleRequestStream(streamId, buf);
        }
    }

    /** Incremental parse of the peer's unidirectional streams. */
    private void handleUnidirectional(long streamId, StreamBuffer buf) {
        long control = client ? 3 : 2;
        long peerEncoder = client ? 7 : 6;
        long peerDecoder = client ? 11 : 10;
        if (streamId == control) {
            parseControlFrames(buf);
        } else if (streamId == peerEncoder) {
            // The type byte once, then the instructions as they arrive.
            var type = buf.takeTypeByteOnce();
            if (type == STREAM_TYPE_QPACK_ENCODER) {
                var rest = buf.remaining();
                if (rest.length > 0) {
                    decoder.processEncoderInstructions(java.nio.ByteBuffer.wrap(rest));
                    buf.markConsumed(rest.length);
                }
            } else if (type >= 0) {
                LOG.debug("Unexpected stream type {} on the peer encoder stream {}", type, streamId);
            }
        } else if (streamId == peerDecoder) {
            // Section Acknowledgments / Insert Count Increment — consumed
            // (Insert Count Increment tracking is not implemented).
            buf.markConsumed(buf.remaining().length);
        } else {
            // An unknown unidirectional stream from the peer — ignore
            // (server push streams are out of scope, C5).
        }
    }

    /** Parses frames from the peer's control stream as they arrive. */
    private void parseControlFrames(StreamBuffer buf) {
        if (buf.isFinished()) {
            // Drain whatever is left on close.
            buf.markConsumed(buf.remaining().length);
            return;
        }
        // The type byte precedes the first frame (one-shot).
        var type = buf.takeTypeByteOnce();
        if (type == -2) {
            return; // no data yet
        }
        if (type != -1 && type != STREAM_TYPE_CONTROL) {
            LOG.debug("Expected the control stream type 0, got {} — ignoring", type);
            return;
        }
        if (buf.remaining().length == 0) {
            return;
        }
        try {
            var b = java.nio.ByteBuffer.wrap(buf.remaining());
            var frame = frameCodec.decodeFrame(b);
            buf.markConsumed(b.position());
            switch (frame.type()) {
                case SETTINGS -> remoteSettings = Http3Settings.decode(frame.payload());
                case GOAWAY -> {
                    var idBuf = frame.payload().duplicate();
                    goawayLastStreamId = Http3FrameCodec.decodeVarInt(idBuf);
                    LOG.debug("GOAWAY received, last stream {}", goawayLastStreamId);
                }
                default -> LOG.debug("Ignoring control-stream frame {}", frame.type());
            }
        } catch (RuntimeException e) {
            // The frame is not yet complete — wait for more data.
        }
    }

    /**
     * A finished request stream: the client parses the response, the server
     * parses the request and dispatches it.
     */
    private void handleRequestStream(long streamId, StreamBuffer buf) {
        var data = buf.remaining();
        if (data.length == 0) {
            return;
        }
        if (client) {
            var b = java.nio.ByteBuffer.wrap(data);
            var frame = frameCodec.decodeFrame(b);
            if (frame.type() != Http3FrameType.HEADERS) {
                failResponse(streamId, "First response frame is " + frame.type() + ", expected HEADERS");
                return;
            }
            var headers = decoder.decode(frame.payload().duplicate());
            ackSectionIfDynamic(streamId, frame.payload());
            // The body follows the HEADERS frame as DATA frame(s).
            var bodyOut = new java.io.ByteArrayOutputStream();
            while (b.hasRemaining()) {
                var f = frameCodec.decodeFrame(b);
                if (f.type() == Http3FrameType.DATA) {
                    writeTo(bodyOut, f.payload());
                }
            }
            completeResponse(streamId, headers, bodyOut.toByteArray());
        } else {
            var b = java.nio.ByteBuffer.wrap(data);
            var frame = frameCodec.decodeFrame(b);
            if (frame.type() != Http3FrameType.HEADERS) {
                LOG.warn("First request frame on stream {} is {}, expected HEADERS", streamId, frame.type());
                return;
            }
            var headers = decoder.decode(frame.payload().duplicate());
            ackSectionIfDynamic(streamId, frame.payload());
            var bodyOut = new java.io.ByteArrayOutputStream();
            while (b.hasRemaining()) {
                var f = frameCodec.decodeFrame(b);
                if (f.type() == Http3FrameType.DATA) {
                    writeTo(bodyOut, f.payload());
                }
            }
            var request = adapter.adaptRequest(headers, ByteBuffer.wrap(bodyOut.toByteArray()));
            var callback = requestCallback;
            if (callback == null) {
                LOG.warn("Request on stream {} with no dispatch callback configured", streamId);
                return;
            }
            var response = callback.respond(streamId, request);
            if (response != null) {
                sendResponse(streamId, adapter.adaptResponseHeaders(response),
                        toBytes(adapter.adaptResponseBody(response)));
            } else {
                endpoint.sendStreamData(streamId, new byte[0], true);
            }
        }
    }

    /**
     * Sends the Section Acknowledgment for a decoded header block — and only
     * when the block declared a non-zero Required Insert Count (RFC 9204
     * §4.4.1: "the decoder emits a Section Acknowledgment" after processing
     * a section whose declared Required Insert Count is not zero). A Section
     * Acknowledgment for an all-static section is a QPACK_DECODER_STREAM_ERROR
     * on strict peers (aioquic/pylsqpack closes the connection with 0x202).
     */
    private void ackSectionIfDynamic(long streamId, java.nio.ByteBuffer section) {
        if (decoder.declaredRequiredInsertCount(section) != 0) {
            sendSectionAcknowledgment(streamId);
        }
    }

    /** Sends the Section Acknowledgment for a decoded header block (RFC 9204 §4.4.1). */
    private void sendSectionAcknowledgment(long streamId) {
        if (qpackDecoderStream == -1) {
            return;
        }
        endpoint.sendStreamData(qpackDecoderStream,
                decoder.encodeSectionAcknowledgment(streamId).array(), false);
    }

    private void failResponse(long streamId, String message) {
        LOG.warn("Response on stream {}: {}", streamId, message);
        var f = responseFutures.remove(streamId);
        if (f != null) {
            f.completeExceptionally(new IllegalStateException(message));
        }
    }

    private void completeResponse(long streamId, List<Map.Entry<String, String>> headers, byte[] body) {
        var f = responseFutures.remove(streamId);
        if (f == null) {
            return;
        }
        try {
            f.complete(adapter.adaptResponse(headers, body));
        } catch (RuntimeException e) {
            f.completeExceptionally(e);
        }
    }

    /** Writes the remaining bytes of a buffer to a stream. */
    private static void writeTo(java.io.OutputStream out, ByteBuffer b) {
        var d = b.duplicate();
        var rest = new byte[d.remaining()];
        d.get(rest);
        try {
            out.write(rest);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The remaining bytes of a buffer (a copy — buffers may be views). */
    private static byte[] toBytes(ByteBuffer buf) {
        if (buf == null || !buf.hasRemaining()) {
            return new byte[0];
        }
        var b = buf.duplicate();
        var out = new byte[b.remaining()];
        b.get(out);
        return out;
    }

    // ------------------------------------------------------------------
    // Observability / lifecycle
    // ------------------------------------------------------------------

    /** The remote SETTINGS (null until received). */
    public Http3Settings remoteSettings() {
        return remoteSettings;
    }

    /** The local SETTINGS sent on the control stream. */
    public Http3Settings localSettings() {
        return localSettings;
    }

    /** The last stream ID of a received GOAWAY, or -1. */
    public long goawayLastStreamId() {
        return goawayLastStreamId;
    }

    /** The endpoint's role. */
    public boolean isClient() {
        return client;
    }

    @Override
    public void close() {
        endpoint.close();
    }
}
