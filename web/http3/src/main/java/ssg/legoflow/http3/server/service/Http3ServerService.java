package ssg.legoflow.http3.server.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpRequestHandler;
import ssg.legoflow.http3.quic.QuicSettings;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * Service-based HTTP/3 server (DP/DF/service branch, C5).
 *
 * <p>The service owns the socket lifecycle: a non-blocking bound
 * {@link DatagramChannel} wrapped in a {@link UdpDataChannel} is registered
 * with the channel manager and driven by its selector — the service branch
 * has NO self-owned acceptor (UDP has no connect to accept; a new QUIC
 * connection IS its first Initial packet). The handler demultiplexes each
 * inbound datagram by destination connection ID onto a per-connection
 * {@link ssg.legoflow.http3.quic.QuicUdpEndpoint} — long headers are
 * self-describing (RFC 9000 §17.2: the DCID length is byte 5, the DCID
 * starts at byte 6), short headers carry the server's own fixed-length
 * source CID — and replies leave through
 * {@code UdpDataChannel::sendTo} (the {@code QuicDatagramSink} seam). The
 * HTTP/3 layer is the branch-agnostic {@link ssg.legoflow.http3.Http3UdpConnection}
 * — the socket branch runs the same code; only where the datagrams come
 * from and go differs.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var server = Http3ServerService.builder(0)
 *     .cert(chain, key)
 *     .handler((ctx, request) -> HttpResponse.of(HttpStatus.OK, "pong"))
 *     .build();
 * server.connect(ctx);
 * int port = server.localPort();
 * }</pre>
 *
 * @since 0.1.0
 */
public final class Http3ServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final int port;
    private final X509Certificate[] chain;
    private final PrivateKey key;
    private final HttpRequestHandler requestHandler;
    private final QuicSettings quicSettings;

    private volatile UdpDataChannel udpChannel;
    private volatile Http3ServerChannelHandler handler;

    Http3ServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "HTTP/3 Server Service",
                        builder.priority, builder.dependencies));
        this.port = builder.port;
        this.chain = builder.chain;
        this.key = builder.key;
        this.requestHandler = builder.requestHandler;
        this.quicSettings = builder.quicSettings != null ? builder.quicSettings : new QuicSettings();
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // The base AbstractService.connect() has already transitioned the
        // processor to CONNECTING — do not transition again here.
        if (requestHandler == null) {
            throw new IllegalStateException("the HTTP/3 server service requires a request handler");
        }
        try {
            // The service owns the socket: non-blocking bound UDP channel,
            // driven by the channel manager's selector.
            var raw = DatagramChannel.open();
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(port));
            this.udpChannel = udp;

            this.handler = new Http3ServerChannelHandler(this);
            ctx.registerChannel(this, udp, handler);
        } catch (IOException e) {
            throw new RuntimeException("HTTP/3 server service failed to start on port " + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        // Close the connections FIRST: their CONNECTION_CLOSE frames must
        // leave through the channel, and the manager's unregister closes it.
        try {
            if (handler != null) {
                handler.closeAllConnections();
            }
        } catch (Exception ignored) {}
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null && udpChannel != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (udpChannel != null) {
                udpChannel.close();
            }
        } catch (Exception ignored) {}
        udpChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the bound port, or -1 before connect. */
    public int localPort() {
        var udp = udpChannel;
        if (udp == null) {
            return -1;
        }
        try {
            var addr = udp.getLocalAddress();
            return addr instanceof InetSocketAddress isa ? isa.getPort() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** The manager-driven channel (after connect; the datagram sink). */
    public UdpDataChannel channel() {
        return udpChannel;
    }

    /** The channel handler for the manager pipeline (after connect). */
    public ChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the channel handler is wired during connect");
        }
        return h;
    }

    /** The request dispatch (set via the builder). */
    public HttpRequestHandler requestHandler() {
        return requestHandler;
    }

    /** The certificate chain presented in the TLS handshake. */
    public X509Certificate[] chain() {
        return chain;
    }

    /** The private key of the end-entity certificate. */
    public PrivateKey key() {
        return key;
    }

    /** The QUIC transport settings for new connections. */
    public QuicSettings quicSettings() {
        return quicSettings;
    }

    /** The number of active QUIC connections (teardown + tests). */
    public int activeConnections() {
        var h = handler;
        return h == null ? 0 : h.connectionCount();
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final int port;
        private X509Certificate[] chain;
        private PrivateKey key;
        private HttpRequestHandler requestHandler;
        private QuicSettings quicSettings;
        private String name = "http3-server";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(int port) {
            this.port = port;
        }

        /** The certificate chain to present, end-entity first + its private key. */
        public Builder cert(X509Certificate[] chain, PrivateKey key) {
            this.chain = chain;
            this.key = key;
            return this;
        }

        /** The request dispatch for decoded HTTP requests. */
        public Builder handler(HttpRequestHandler h) {
            this.requestHandler = h;
            return this;
        }

        /** QUIC transport settings for new connections (defaults if null). */
        public Builder quicSettings(QuicSettings s) {
            this.quicSettings = s;
            return this;
        }

        public Builder name(String n) {
            this.name = n;
            return this;
        }

        public Builder dependencies(String... d) {
            var list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }

        public Builder priority(int p) {
            this.priority = p;
            return this;
        }

        public Http3ServerService build() {
            return new Http3ServerService(this);
        }
    }

    public static Builder builder(int port) {
        return new Builder(port);
    }
}
