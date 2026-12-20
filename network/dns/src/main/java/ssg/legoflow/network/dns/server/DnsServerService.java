package ssg.legoflow.network.dns.server;

import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Service-based DNS server (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking bound
 * {@code DatagramChannel} (wrapped in a {@link UdpDataChannel}) and a
 * non-blocking {@code ServerSocketChannel} (wrapped in a
 * {@link ServerDataChannel}) are registered with the service channel
 * manager and driven by its selector. Incoming datagrams are fed to the
 * branch-agnostic core {@link DnsServer#handleUdpQuery(byte[],
 * java.net.SocketAddress, DnsResponseSink)} with a sink over the
 * manager-driven channel; accepted TCP connections get a per-connection
 * {@code PipelineByteTransport} exposed through a stream view and are
 * handed to {@link DnsServer#handleTcpExchange}. The protocol logic is
 * the same code the socket branch uses — only where the bytes come from
 * differs.
 *
 * <p>With a port-0 bind request the UDP channel gets a kernel-assigned
 * ephemeral port; the TCP listener is pinned to the port UDP actually
 * bound (mirrors the socket branch's {@code DnsServer.start()}).
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var dns = DnsServerService.builder("localhost", 0)
 *     .zones(zone)
 *     .build();
 * services.register(dns);
 * dns.connect(ctx);
 * int port = dns.port();
 * }</pre>
 *
 * @since 0.3.0
 */
public final class DnsServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    /** One-shot TCP read/flush budget: the SERVER read must outlast the
     *  CLIENT's legitimate worst case (the query bytes stuck in the
     *  client's outbound queue past a selector-drain starvation), and the
     *  flush-before-close (D-12) must outlast the writable-event drain
     *  starving — both ride the 90 s E2E scale (D-38/D-39, the db/mail
     *  precedent): under full parallel-suite load the drain tasks can be
     *  starved for the documented whole-JVM stall regime, and a 30 s
     *  budget failed in exactly that regime — run 134701147783's 3000-
     *  exchange one-shot loop failed with a bare EOF ("Connection closed
     *  before message length") inside a ~3-min whole-machine stall window
     *  where the client's query write was starved past the 30 s server
     *  read deadline. A vanished peer does NOT hold either budget: the
     *  read fails at its deadline and the drain's write fails fast,
     *  latching the transport closed so the flush returns false at its
     *  open check. The client pairs this with bounded exchange retries
     *  ({@code DnsClientService}). */
    private static final long DEFAULT_TCP_READ_TIMEOUT_MS = 90_000;
    private static final Logger LOG = LoggerFactory.getLogger(DnsServerService.class);

    private final String bindHost;
    private final int configuredPort;
    private final DnsServer server;
    private final Duration tcpReadTimeout;

    private volatile UdpDataChannel udpChannel;
    private volatile ServerDataChannel serverChannel;
    private volatile DnsServerServiceHandler handler;

    DnsServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "DNS Server Service",
                        builder.priority, builder.dependencies));
        this.bindHost = builder.host;
        this.configuredPort = builder.port;
        this.tcpReadTimeout = builder.tcpReadTimeout != null
                ? builder.tcpReadTimeout : Duration.ofMillis(DEFAULT_TCP_READ_TIMEOUT_MS);
        if (builder.dnsHandler != null) {
            this.server = new DnsServer(
                    new InetSocketAddress(builder.host, builder.port), builder.dnsHandler);
        } else {
            this.server = new DnsServer(
                    new InetSocketAddress(builder.host, builder.port));
            for (var zone : builder.zones) {
                this.server.addZone(zone);
            }
        }
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            // 1. The service owns the sockets: non-blocking UDP + TCP.
            //
            // The UDP→TCP bind pair is not atomic: under parallel load another
            // socket can take the UDP-allocated port for TCP in the gap between
            // the two binds (observed: BindException in doConnect on a loaded
            // CI runner, run 131857053074). Retry the whole pair with a fresh
            // kernel-assigned port — the same fix the socket branch's
            // DnsServer.start() carries (run 129734488109); the channels are
            // registered only after BOTH binds succeeded, so no loop ever runs
            // against a doomed channel. The retries carry the same growing
            // backoff DnsServer.start() applies (bindBackoff) — three
            // immediate retries collided in a row on the windows agent under
            // parallel load (run 134111499609); the next attempt needs the
            // sibling's allocation to settle first.
            IOException last = null;
            for (int attempt = 1; attempt <= 5; attempt++) {
                if (attempt > 1) {
                    DnsServer.bindBackoff(attempt);
                }
                UdpDataChannel udp = null;
                ServerDataChannel tcp = null;
                try {
                    var rawUdp = DatagramChannel.open();
                    udp = new UdpDataChannel(rawUdp);
                    udp.bind(new InetSocketAddress(bindHost, configuredPort));

                    // Pin the TCP listener to the port UDP actually bound: with a
                    // port-0 request two independent binds would land on different
                    // kernel-assigned ephemeral ports (mirrors DnsServer.start()).
                    var bound = (InetSocketAddress) udp.getLocalAddress();
                    var serverSocketChannel = ServerSocketChannel.open();
                    serverSocketChannel.bind(new InetSocketAddress(bound.getAddress(), bound.getPort()));
                    tcp = new ServerDataChannel(serverSocketChannel);
                    this.udpChannel = udp;
                    this.serverChannel = tcp;
                    break;
                } catch (BindException e) {
                    last = e;
                    LOG.warn("DNS server service bind contention, attempt {}: {}", attempt, e.toString());
                    closeQuietly(udp);
                    closeQuietly(tcp);
                } catch (Exception e) {
                    closeQuietly(udp);
                    closeQuietly(tcp);
                    throw e;
                }
            }
            if (udpChannel == null) {
                throw new RuntimeException("DNS server service failed to start", last);
            }

            // 2. Register both with the manager; one handler serves the UDP
            //    datagrams and the accepted TCP connections (both flow
            //    through the service's channel pipeline).
            //
            // registerChannel would add the handler to the pipeline itself;
            // the UDP and server channels share the name-keyed pipeline, so
            // adding it there too would attach it TWICE — fireConnect on an
            // accepted channel would then run onConnect twice (two transports,
            // two exchange threads; the first finally closes the channel from
            // under the second — observed: client and server both seeing EOF
            // mid-exchange). Register the UDP channel without a handler and
            // add the single one explicitly.
            this.handler = new DnsServerServiceHandler(this);
            ctx.registerChannel(this, udpChannel, null);
            ctx.registerServerChannel(this, serverChannel);
            var pipeline = ctx.getChannelManager().getChannelPipeline(this);
            if (pipeline != null) {
                pipeline.addLast(handler);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("DNS server service failed to start", e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
                mgr.unregisterServerChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (udpChannel != null) udpChannel.close();
        } catch (Exception ignored) {}
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (Exception ignored) {}
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the port the service is listening on, or -1 before connect. */
    public int port() {
        var addr = boundAddress();
        return addr != null ? addr.getPort() : -1;
    }

    /** Returns the actual bound address (useful when binding to port 0). */
    public InetSocketAddress boundAddress() {
        var udp = udpChannel;
        if (udp == null) return null;
        try {
            return (InetSocketAddress) udp.getLocalAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /** Delegates to the branch-agnostic core's statistics. */
    public long queriesReceived() { return server.queriesReceived(); }

    /** Delegates to the branch-agnostic core's statistics. */
    public long responsesSent() { return server.responsesSent(); }

    /** Returns the wrapped protocol core (branch-agnostic). */
    public DnsServer getServer() { return server; }

    /** Returns the channel handler (after connect). */
    public DnsServerServiceHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException(
                    "connect() has not been called — the handler is wired during connect");
        }
        return h;
    }

    /** Per-connection TCP read timeout for the accept path. */
    Duration tcpReadTimeout() { return tcpReadTimeout; }

    /** Remote peer address of an accepted TCP connection, or null. */
    static SocketAddress peerOf(DataChannel channel) {
        if (channel instanceof TcpDataChannel tcp) {
            try {
                return tcp.getSocketChannel().getRemoteAddress();
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // best-effort teardown of a bind that already failed
            }
        }
    }

    @Override
    protected ByteBuffer[] convertToOutput(ssg.legoflow.blocks.Context ctx, ByteBuffer... input) {
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(ssg.legoflow.blocks.Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    public static class Builder {
        private final String host; private final int port;
        private String name = "dns-server";
        private List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private Duration tcpReadTimeout;
        private DnsHandler dnsHandler;
        private final List<AuthoritativeZone> zones = new java.util.ArrayList<>();

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder name(String n) { this.name = n; return this; }
        /** Per-connection TCP read/flush timeout (default 90 s, the 90 s
         *  E2E scale — see {@code DEFAULT_TCP_READ_TIMEOUT_MS}). */
        public Builder timeout(Duration t) { this.tcpReadTimeout = t; return this; }
        public Builder handler(DnsHandler h) { this.dnsHandler = h; return this; }
        public Builder zones(AuthoritativeZone... zs) {
            for (var z : zs) zones.add(z);
            return this;
        }
        public Builder dependencies(String... d) {
            java.util.List<String> list = new java.util.ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d);
            this.dependencies = list;
            return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public DnsServerService build() { return new DnsServerService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
