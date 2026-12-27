package ssg.legoflow.http3.client.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.http.core.HttpHeaders;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http3.Http3UdpConnection;
import ssg.legoflow.http3.quic.QuicSettings;
import ssg.legoflow.http3.quic.QuicTls13Trust;
import ssg.legoflow.http3.quic.QuicUdpEndpoint;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.util.Map;
import java.nio.channels.DatagramChannel;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Service-based HTTP/3 client (DP/DF/service branch, C5).
 *
 * <p>The service owns one bound datagram channel (wildcard, ephemeral
 * port) registered with the channel manager, and ONE QUIC connection to
 * the configured peer — the same one-connection-per-service shape as the
 * CoAP client. Outbound datagrams leave through
 * {@code UdpDataChannel::sendTo} (the {@code QuicDatagramSink} seam); the
 * manager feeds inbound datagrams to the connection's
 * {@link QuicUdpEndpoint#onDatagram}. The HTTP/3 layer is the branch-agnostic
 * {@link Http3UdpConnection} — the same code the other branches run.
 *
 * <p>The channel is opened in the FAMILY of the resolved server address
 * (D-13b, the CoAP lesson): a dual-stack wildcard socket loses
 * single-stack loopback datagrams on JDK 25 / Darwin.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var client = Http3ClientService.builder("localhost", port, trust)
 *     .build();
 * client.connect(ctx);
 * var response = client.send(HttpRequest.of(HttpMethod.GET, "/echo"))
 *         .get(30, TimeUnit.SECONDS);
 * }</pre>
 *
 * @since 0.1.0
 */
public final class Http3ClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final String host;
    private final int port;
    private final QuicTls13Trust trust;
    private final QuicSettings quicSettings;

    private volatile UdpDataChannel udpChannel;
    private volatile Http3ClientChannelHandler handler;
    private volatile QuicUdpEndpoint endpoint;
    private volatile Http3UdpConnection connection;

    Http3ClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "HTTP/3 Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.trust = builder.trust;
        this.quicSettings = builder.quicSettings != null ? builder.quicSettings : new QuicSettings();
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // The base AbstractService.connect() has already transitioned the
        // processor to CONNECTING — do not transition again here.
        if (trust == null) {
            throw new IllegalStateException("the HTTP/3 client service requires a trust policy");
        }
        try {
            var peer = new InetSocketAddress(host, port);
            // Family-matched channel (D-13b): resolve the target and open
            // a channel in that family — a dual-stack wildcard loses
            // single-stack loopback datagrams on JDK 25 / Darwin.
            java.net.InetAddress resolved = peer.getAddress() != null
                    ? peer.getAddress() : java.net.InetAddress.getByName(host);
            var family = resolved instanceof Inet6Address
                    ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET;
            var raw = DatagramChannel.open(family);
            var udp = new UdpDataChannel(raw);
            var any = family == StandardProtocolFamily.INET6
                    ? Inet6Address.getByName("::") : Inet4Address.getByName("0.0.0.0");
            udp.bind(new InetSocketAddress(any, 0));
            this.udpChannel = udp;

            this.handler = new Http3ClientChannelHandler(this);
            ctx.registerChannel(this, udp, handler);

            // One QUIC connection to the configured peer.
            var endpoint = QuicUdpEndpoint.client(peer, quicSettings,
                    udp::sendTo, trust, List.of("h3"));
            var connection = new Http3UdpConnection(endpoint, true);
            endpoint.setStreamListener(sd -> connection.onStreamData(
                    sd.streamId(), sd.offset(), sd.data(), sd.fin()));
            endpoint.setOnHandshakeComplete(ep -> connection.initialize());
            this.endpoint = endpoint;
            this.connection = connection;
            endpoint.start();
        } catch (IOException e) {
            throw new RuntimeException("HTTP/3 client service failed to connect to " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        // Close the connection FIRST: its CONNECTION_CLOSE must leave through
        // the channel, and the manager's unregister closes the channel.
        try {
            var connection = this.connection;
            if (connection != null) {
                connection.close();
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
        endpoint = null;
        connection = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /**
     * Sends one HTTP request on the connection and returns the response
     * future (the caller applies the wait budget).
     *
     * @param request the request to send
     * @return the response future
     */
    public CompletableFuture<HttpResponse> send(HttpRequest request) {
        var connection = this.connection;
        if (connection == null || !endpoint().handshakeComplete()) {
            throw new IllegalStateException("the client is not connected");
        }
        return connection.sendRequest(buildRequestHeaders(request), bodyBytes(request));
    }

    /** The QUIC endpoint (after connect). */
    public QuicUdpEndpoint endpoint() {
        var e = endpoint;
        if (e == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        return e;
    }

    /** The HTTP/3 session (after connect). */
    public Http3UdpConnection connection() {
        var c = connection;
        if (c == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        return c;
    }

    /** The manager-driven channel (after connect). */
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

    /**
     * The RFC 9114 request header fields: the pseudo-headers
     * ({@code :method}, {@code :scheme}, {@code :authority}, {@code :path})
     * + the request's regular headers.
     */
    private List<Map.Entry<String, String>> buildRequestHeaders(HttpRequest request) {
        var headers = new ArrayList<Map.Entry<String, String>>();
        headers.add(new AbstractMap.SimpleEntry<>(":method", request.getMethod().name()));
        headers.add(new AbstractMap.SimpleEntry<>(":scheme", "https"));
        headers.add(new AbstractMap.SimpleEntry<>(":authority", authority()));
        headers.add(new AbstractMap.SimpleEntry<>(":path", request.getUri()));
        for (String name : request.getHeaders().names()) {
            if (name.equalsIgnoreCase(HttpHeaders.HOST)) {
                continue; // :authority covers the Host header (RFC 9114 §4.2.1)
            }
            for (String value : request.getHeaders().getAll(name)) {
                headers.add(new AbstractMap.SimpleEntry<>(name, value));
            }
        }
        return headers;
    }

    /** The dial address as an HTTP origin form (port included when not 443). */
    private String authority() {
        return port == 443 ? host : host + ":" + port;
    }

    private static byte[] bodyBytes(HttpRequest request) {
        var body = request.getBody();
        if (body == null || !body.hasRemaining()) {
            return new byte[0];
        }
        var b = body.duplicate();
        var out = new byte[b.remaining()];
        b.get(out);
        return out;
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
        private final String host;
        private final int port;
        private QuicTls13Trust trust;
        private QuicSettings quicSettings;
        private String name = "http3-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(String host, int port, QuicTls13Trust trust) {
            this.host = host;
            this.port = port;
            this.trust = trust;
        }

        /** QUIC transport settings (defaults if null). */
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

        public Http3ClientService build() {
            return new Http3ClientService(this);
        }
    }

    public static Builder builder(String host, int port, QuicTls13Trust trust) {
        return new Builder(host, port, trust);
    }
}
