package ssg.legoflow.media.rtsp.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ssg.legoflow.media.rtsp.protocol.*;
import ssg.legoflow.media.rtsp.server.RtspServer;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * RTSP client for controlling media streams.
 *
 * <p>Provides high-level methods for the RTSP request/response exchange:
 * OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER.
 *
 * <p>The client manages CSeq numbering and session tracking automatically.
 *
 * <p>Usage:
 * <pre>{@code
 * var client = new RtspClient("rtsp://server/media");
 * var options = client.options();
 * var sdp = client.describe();
 * var setup = client.setup("RTP/AVP;unicast;client_port=8000-8001");
 * var play = client.play();
 * client.teardown();
 * }</pre>
 *
 * @since 0.1.0
 */
public final class RtspClient implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RtspClient.class);

    private final URI serverUri;
    private final AtomicInteger cseqCounter;
    private final RtspServer serverRef;
    private final RtspConnection connection;
    private volatile RtspClientSession session;
    private volatile boolean closed;

    /**
     * Creates a standalone RTSP client (no server reference required).
     *
     * @param serverUri the RTSP server URI
     */
    public RtspClient(URI serverUri) {
        this(serverUri, null, null);
    }

    /**
     * Creates a standalone RTSP client (no server reference required).
     *
     * @param uri the RTSP server URI string
     */
    public RtspClient(String uri) {
        this(URI.create(uri), null, null);
    }

    /**
     * Creates an RTSP client connecting to the given URI.
     *
     * <p>For testing, this client can work with a local {@link RtspServer}
     * instance directly without TCP networking.
     *
     * @param serverUri the RTSP server URI
     * @param server    the server to communicate with (for testing)
     */
    public RtspClient(URI serverUri, RtspServer server) {
        this(serverUri, server, null);
    }

    /**
     * Creates an RTSP client for the given URI string with a server reference.
     *
     * @param uri    the RTSP server URI string
     * @param server the server reference
     */
    public RtspClient(String uri, RtspServer server) {
        this(URI.create(uri), server, null);
    }

    /**
     * Creates an RTSP client backed by a real TCP connection (socket branch).
     *
     * <p>Requests are written to, and responses read from, the given
     * {@link RtspConnection} — the production path used against real RTSP
     * servers (e.g. the interop tests).
     *
     * @param serverUri  the RTSP server URI
     * @param connection the established TCP connection
     */
    public RtspClient(URI serverUri, RtspConnection connection) {
        this(serverUri, null, Objects.requireNonNull(connection, "connection"));
    }

    /**
     * Creates an RTSP client for the given URI string over a real TCP
     * connection (socket branch).
     *
     * @param uri        the RTSP server URI
     * @param connection the established TCP connection
     */
    public RtspClient(String uri, RtspConnection connection) {
        this(URI.create(uri), connection);
    }

    /**
     * Creates an RTSP client.
     *
     * @param serverUri  the RTSP server URI
     * @param server     the in-memory server (testing), or null
     * @param connection the TCP connection (socket branch), or null
     */
    public RtspClient(URI serverUri, RtspServer server, RtspConnection connection) {
        this.serverUri = Objects.requireNonNull(serverUri, "serverUri");
        this.serverRef = server; // standalone: server may be null
        this.connection = connection; // may be null (in-memory / test-only)
        this.cseqCounter = new AtomicInteger(0);
        this.closed = false;
    }

    /**
     * Sends an OPTIONS request to query server capabilities.
     *
     * @return the server response
     */
    public RtspResponse options() {
        var request = RtspRequest.builder(RtspMethod.OPTIONS, serverUri)
                .cseq(nextCseq())
                .userAgent("LegoFlow-RTSP-Client/2.0")
                .build();
        return send(request);
    }

    /**
     * Sends a DESCRIBE request to get the media description (SDP).
     *
     * @return the server response containing SDP
     */
    public RtspResponse describe() {
        var request = RtspRequest.builder(RtspMethod.DESCRIBE, serverUri)
                .cseq(nextCseq())
                .accept("application/sdp")
                .userAgent("LegoFlow-RTSP-Client/2.0")
                .build();
        return send(request);
    }

    /**
     * Sends a SETUP request to establish transport.
     *
     * @param transport the Transport header value
     * @return the setup result with session and transport info
     */
    public SetupResult setup(String transport) {
        return setup(transport, null);
    }

    /**
     * Sends a SETUP request to establish transport for a specific media.
     *
     * <p>Per RFC 7826 the SETUP request targets the media's control URL
     * (the {@code a=control} attribute in the DESCRIBE SDP) — e.g.
     * {@code rtsp://host/path/trackID=0} for gortsplib-based servers
     * (MediaMTX). When {@code mediaUri} is null the client's base URI is
     * used (servers without per-track control URLs).
     *
     * @param transport the Transport header value
     * @param mediaUri  the media control URL, or null for the base URI
     * @return the setup result with session and transport info
     */
    public SetupResult setup(String transport, URI mediaUri) {
        URI target = mediaUri != null ? mediaUri : serverUri;
        var builder = RtspRequest.builder(RtspMethod.SETUP, target)
                .cseq(nextCseq())
                .transport(transport)
                .userAgent("LegoFlow-RTSP-Client/2.0");
        if (session != null) {
            builder.session(session.sessionId());
        }
        var response = send(builder.build());

        if (!response.isSuccess()) {
            throw new RuntimeException("SETUP failed: " + response.status());
        }

        String sessionId = response.headers().sessionId()
                .orElseThrow(() -> new RuntimeException("No Session in SETUP response"));
        int timeout = response.headers().sessionTimeout().orElse(60);
        TransportHeader serverTransport = TransportHeader.parse(
                response.headers().first(RtspHeaders.TRANSPORT).orElse(transport));

        var result = new SetupResult(sessionId, timeout, serverTransport);
        session = new RtspClientSession(result);
        return result;
    }

    /**
     * Sends a PLAY request to start playback.
     *
     * @return the server response
     */
    public RtspResponse play() {
        return play("npt=0-");
    }

    /**
     * Sends a PLAY request with a specific range.
     *
     * @param range the Range header value
     * @return the server response
     */
    public RtspResponse play(String range) {
        requireSession();
        var request = RtspRequest.builder(RtspMethod.PLAY, serverUri)
                .cseq(nextCseq())
                .session(session.sessionId())
                .range(range)
                .build();
        return send(request);
    }

    /**
     * Sends a PAUSE request to pause playback.
     *
     * @return the server response
     */
    public RtspResponse pause() {
        requireSession();
        var request = RtspRequest.builder(RtspMethod.PAUSE, serverUri)
                .cseq(nextCseq())
                .session(session.sessionId())
                .build();
        return send(request);
    }

    /**
     * Sends a TEARDOWN request to end the session.
     *
     * @return the server response
     */
    public RtspResponse teardown() {
        requireSession();
        var request = RtspRequest.builder(RtspMethod.TEARDOWN, serverUri)
                .cseq(nextCseq())
                .session(session.sessionId())
                .build();
        var response = send(request);
        if (session != null) {
            session.terminate();
        }
        return response;
    }

    /**
     * Sends a GET_PARAMETER request (used as keep-alive).
     *
     * @return the server response
     */
    public RtspResponse getParameter() {
        requireSession();
        var request = RtspRequest.builder(RtspMethod.GET_PARAMETER, serverUri)
                .cseq(nextCseq())
                .session(session.sessionId())
                .build();
        var response = send(request);
        if (session != null) {
            session.markKeepAlive();
        }
        return response;
    }

    /**
     * Returns the current session, or empty if not established.
     *
     * @return the session
     */
    public Optional<RtspClientSession> session() {
        return Optional.ofNullable(session);
    }

    /**
     * Returns the current CSeq counter value.
     *
     * @return the current CSeq
     */
    public int currentCseq() {
        return cseqCounter.get();
    }

    private RtspResponse send(RtspRequest request) {
        LOG.debug("Sending: {}", request);
        RtspResponse response;
        if (connection != null) {
            // Socket branch: real exchange over TCP against a live server
            try {
                connection.send(request);
                response = connection.receive();
            } catch (IOException e) {
                throw new RuntimeException("RTSP exchange failed over " + connection.remoteAddress(), e);
            }
        } else if (serverRef != null) {
            response = serverRef.handleRequest(request);
        } else {
            // Standalone mode (no connection, no server): return OK placeholder
            // for methods that don't need a server. This path is test-only —
            // production use requires an RtspConnection.
            response = ssg.legoflow.media.rtsp.protocol.RtspResponse.builder(ssg.legoflow.media.rtsp.protocol.RtspStatus.OK)
                    .cseq(request.headers().cseq())
                    .build();
        }
        LOG.debug("Received: {}", response);
        return response;
    }

    private int nextCseq() {
        return cseqCounter.incrementAndGet();
    }

    private void requireSession() {
        if (session == null) {
            throw new IllegalStateException("No active session. Call setup() first.");
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (session != null && session.isActive()) {
                try {
                    teardown();
                } catch (Exception e) {
                    LOG.debug("Error during teardown on close", e);
                }
            }
            if (connection != null) {
                connection.close();
            }
        }
    }

    @Override
    public String toString() {
        return "RtspClient[uri=" + serverUri + ", session=" + session + "]";
    }
}
