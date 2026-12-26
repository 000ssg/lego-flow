package ssg.legoflow.http2.server;

import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.server.SimpleHttpContext;
import ssg.legoflow.http2.connection.Http2Connection;
import ssg.legoflow.http2.connection.Http2ConnectionPreface;
import ssg.legoflow.http2.connection.Http2Settings;
import ssg.legoflow.http2.frame.Http2ErrorCode;
import ssg.legoflow.http2.frame.Http2Frame;
import ssg.legoflow.http2.frame.Http2FrameCodec;
import ssg.legoflow.http2.frame.Http2FrameType;
import ssg.legoflow.http2.frame.Http2Flags;
import ssg.legoflow.http2.stream.Http2Stream;
import ssg.legoflow.http2.stream.Http2StreamState;
import ssg.legoflow.http2.transport.PipelineHttp2Transport;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Channel handler for the HTTP/2 server service (DP/DF/service branch).
 *
 * <p>One {@link PipelineHttp2Transport} + {@link Http2Connection} per
 * accepted channel, served by a long-lived frame loop on a virtual
 * thread: the loop reads bytes off the transport, consumes the
 * 24-byte client preface, splits the remainder into frames (the
 * streaming {@link Http2FrameCodec#decode}), feeds each frame to
 * {@link Http2Connection#processFrame} (which emits the connection-level
 * replies — SETTINGS-ACK, WINDOW_UPDATE, PING-ACK — written straight
 * back), and dispatches a request once its stream reaches
 * {@link Http2StreamState#HALF_CLOSED_REMOTE} (headers + full body
 * received). The response is written via the shared
 * {@link Http2Server#responseFrames} frame construction.
 *
 * <p><b>Multiplexed, long-lived</b> — the one deliberate divergence
 * from the HTTP/1.1 handler: the connection is NOT closed after a
 * single exchange. The loop runs until the peer closes (EOF/RST →
 * {@code onDisconnect}/{@code onError} mark EOF, the loop exits), the
 * service disconnects ({@code stopAll()} closes every transport, the
 * loop's read fails fast), or a read error ends the session.
 *
 * <p>The session is created idempotently ({@code computeIfAbsent}) from
 * BOTH {@code onConnect} and the first {@code onRead} — the manager's
 * accept path is not ordered with the first read (WIP D-16): a fast
 * client's preface can be read before {@code onConnect} has run, so it
 * must be BUFFERED in the ring, not dropped. The loop starts from
 * whichever event creates the session (a CAS guards a double start).
 *
 * <p>Single-writer discipline is preserved: only the loop vthread calls
 * {@code transport.send} for this channel (the selector thread only
 * drains the outbound queue in {@code onWrite}).
 *
 * @since 0.3.0
 */
public final class Http2ServerChannelHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(Http2ServerChannelHandler.class);

    /** Initial inbound ring of the per-connection transport (the default
     *  is 64 KB). Inbound is the preface + a stream of frames — small in
     *  the common case, the ring grows on demand for a large body, so
     *  the 8 KB start only removes the 64 KB pre-allocation multiplied
     *  by the number of accepted connections (the DNS one-shot OOM
     *  shape, run 136373492986). */
    private static final int RING_INITIAL = 8192;

    private static final int READ_BUFFER_SIZE = 64 * 1024;

    private final Http2ServerService service;
    private final Http2RequestAdapter adapter = new Http2RequestAdapter();
    private final ConcurrentHashMap<DataChannel, H2Session> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger loopIds = new AtomicInteger(0);

    public Http2ServerChannelHandler(Http2ServerService service) {
        this.service = service;
    }

    /** Returns the service this handler belongs to. */
    public Http2ServerService getService() { return service; }

    @Override
    public void onConnect(DataChannel channel) {
        if (!(channel instanceof TcpDataChannel)) {
            return;
        }
        var session = sessions.computeIfAbsent(channel, c -> newSession(c));
        startLoop(channel, session);
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        // D-16: the first read can dispatch ahead of onConnect — the bytes
        // must be BUFFERED, not dropped: create the session idempotently.
        var session = sessions.computeIfAbsent(channel, c -> newSession(c));
        session.transport.onRead(channel, data);
        startLoop(channel, session);
    }

    @Override
    public void onWrite(DataChannel channel) {
        var session = sessions.get(channel);
        if (session != null) {
            session.transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var session = sessions.get(channel);
        if (session != null) {
            // A clean EOF: the loop drains whatever is buffered, then
            // exits and tears down (GOAWAY + flush + close). Marking EOF
            // makes its next read return -1 immediately instead of
            // riding the full slice.
            session.transport.markEof();
        }
        closeAcceptedChannel(channel);
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("h2 server channel error: {}", cause.getMessage());
        var session = sessions.get(channel);
        if (session != null) {
            session.transport.markEof();
        }
        closeAcceptedChannel(channel);
    }

    /** Returns the number of live per-connection sessions. */
    public int liveConnectionCount() { return sessions.size(); }

    /**
     * Closes the transport of every live connection (service disconnect):
     * a parked loop read fails fast on the next receive instead of riding
     * out its read slice.
     */
    public void stopAll() {
        for (var entry : sessions.entrySet()) {
            entry.getValue().transport.close();
            closeAcceptedChannel(entry.getKey());
        }
        sessions.clear();
    }

    /**
     * Starts the per-connection frame loop exactly once (the accept path
     * is not ordered with the first read — both events may create the
     * session, so the start is CAS-guarded).
     */
    private void startLoop(DataChannel channel, H2Session session) {
        if (session.loopStarted.compareAndSet(false, true)) {
            Thread.ofVirtual()
                    .name("h2-server-loop-" + loopIds.incrementAndGet())
                    .start(() -> serveLoop(channel, session));
        }
    }

    /** Builds the per-connection session (transport + connection). */
    private H2Session newSession(DataChannel channel) {
        var c = service.getConfig();
        var settings = new Http2Settings();
        settings.set(Http2Settings.MAX_CONCURRENT_STREAMS, c.maxConcurrentStreams());
        settings.set(Http2Settings.INITIAL_WINDOW_SIZE, c.initialWindowSize());
        settings.set(Http2Settings.MAX_FRAME_SIZE, c.maxFrameSize());
        settings.set(Http2Settings.MAX_HEADER_LIST_SIZE, c.maxHeaderListSize());
        settings.set(Http2Settings.HEADER_TABLE_SIZE, c.headerTableSize());
        if (!c.enablePush()) {
            settings.set(Http2Settings.ENABLE_PUSH, 0);
        }
        return new H2Session(new PipelineHttp2Transport(channel, RING_INITIAL),
                new Http2Connection(true, settings));
    }

    /**
     * The per-connection frame loop (runs on a virtual thread): read a
     * slice, feed it (preface, then frames), until the connection is
     * closed or reaches EOF. Teardown is the D-12 flush-before-close
     * shape: GOAWAY (while the ring/queue is still open), flush, remove
     * the session, close the transport, close the accepted socket.
     */
    private void serveLoop(DataChannel channel, H2Session session) {
        var buf = ByteBuffer.allocate(READ_BUFFER_SIZE);
        try {
            while (session.transport.isOpen()) {
                buf.clear();
                int n = session.transport.receiveWithTimeout(
                        buf, service.readTimeoutMs(), TimeUnit.MILLISECONDS);
                if (n < 0) {
                    // -1: closed (service stop / RST), clean EOF (peer FIN,
                    // markEof), or a quiet slice. A quiet slice on a LIVE
                    // multiplexed connection is normal — keep reading.
                    if (!session.transport.isOpen() || session.transport.hasReachedEof()) {
                        break;
                    }
                    continue;
                }
                buf.flip();
                feed(session, buf);
            }
        } catch (Exception e) {
            LOG.debug("h2 connection loop ended: {}", e.getMessage());
        } finally {
            if (session.transport.isOpen()) {
                try {
                    session.transport.send(Http2Frame.goaway(
                            session.connection.lastStreamId(), Http2ErrorCode.NO_ERROR, null).encode());
                } catch (Exception ignored) {
                    // the peer may already be gone; the flush below reports it
                }
                if (!session.transport.flush(service.readTimeoutMs(), TimeUnit.MILLISECONDS)) {
                    LOG.warn("h2 GOAWAY not fully flushed before close — peer may have vanished");
                }
            }
            sessions.remove(channel);
            session.transport.close();
            closeAcceptedChannel(channel);
        }
    }

    /**
     * Feeds a read slice: first consumes the 24-byte client preface
     * (emitting the server's first SETTINGS on completion), then splits
     * the remainder into frames and processes each.
     */
    private void feed(H2Session session, ByteBuffer data) {
        if (!session.prefaceDone) {
            int need = Http2ConnectionPreface.CLIENT_PREFACE_LENGTH - session.prefaceBuf.position();
            int take = Math.min(need, data.remaining());
            for (int i = 0; i < take; i++) {
                session.prefaceBuf.put(data.get());
            }
            if (session.prefaceBuf.position() == Http2ConnectionPreface.CLIENT_PREFACE_LENGTH) {
                session.prefaceBuf.rewind();
                sendFrames(session, session.connection.handlePreface(session.prefaceBuf));
                session.prefaceDone = true;
            } else {
                return; // preface not yet complete
            }
        }
        if (!data.hasRemaining()) {
            return;
        }
        for (var frame : session.codec.decode(data)) {
            handleFrame(session, frame);
        }
    }

    /**
     * Processes one frame through the connection (writing the emitted
     * connection-level replies), then dispatches the request if this
     * frame completed a client stream.
     */
    private void handleFrame(H2Session session, Http2Frame frame) {
        var out = session.connection.processFrame(frame);
        if (!out.isEmpty()) {
            sendFrames(session, out);
        }

        var stream = session.connection.streamManager().getStream(frame.streamId());
        if (stream != null && stream.state() == Http2StreamState.HALF_CLOSED_REMOTE
                && session.dispatched.add(frame.streamId())) {
            dispatch(session, frame, stream);
        }
    }

    /** Serves one completed request stream and writes the response. */
    private void dispatch(H2Session session, Http2Frame frame, Http2Stream stream) {
        try {
            var request = adapter.adapt(stream);
            HttpResponse response;
            try {
                response = service.getRequestHandler()
                        .handle(new SimpleHttpContext(request), request);
            } catch (Exception e) {
                response = HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error: " + e.getMessage());
            }
            if (response == null) {
                response = HttpResponse.of(HttpStatus.OK, "");
            }
            sendFrames(session,
                    Http2Server.responseFrames(adapter, session.connection, stream, response));
            service.countRequest();
        } catch (Exception e) {
            LOG.debug("h2 request dispatch failed on stream {}: {}",
                    frame.streamId(), e.getMessage());
        }
    }

    /** Writes the frames to the session's transport (outbound queue). */
    private void sendFrames(H2Session session, List<Http2Frame> frames) {
        for (var f : frames) {
            session.transport.send(f.encode());
        }
    }

    /**
     * Closes the accepted TCP socket (idempotent — the loop's finally and
     * the manager's EOF path may have closed it already).
     */
    private void closeAcceptedChannel(DataChannel channel) {
        if (channel instanceof TcpDataChannel tcp && tcp.isOpen()) {
            try {
                tcp.close();
            } catch (IOException e) {
                LOG.debug("h2 accepted channel close: {}", e.getMessage());
            }
        }
    }

    /** Per-connection state: the transport, the protocol connection, the
     *  frame splitter, the preface buffer, and the dispatched-stream set. */
    private static final class H2Session {
        final PipelineHttp2Transport transport;
        final Http2Connection connection;
        final Http2FrameCodec codec = new Http2FrameCodec(Http2FrameCodec.Mode.DECODE);
        final ByteBuffer prefaceBuf =
                ByteBuffer.allocate(Http2ConnectionPreface.CLIENT_PREFACE_LENGTH);
        final Set<Integer> dispatched = ConcurrentHashMap.newKeySet();
        volatile boolean prefaceDone = false;
        final AtomicBoolean loopStarted = new AtomicBoolean(false);

        H2Session(PipelineHttp2Transport transport, Http2Connection connection) {
            this.transport = transport;
            this.connection = connection;
        }
    }
}
