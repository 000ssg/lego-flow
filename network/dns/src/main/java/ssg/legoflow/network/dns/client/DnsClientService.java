package ssg.legoflow.network.dns.client;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.network.dns.protocol.DnsCodec;
import ssg.legoflow.network.dns.protocol.DnsHeader;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.transport.DnsTcpFraming;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.DatagramPacketInfo;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.channel.UdpDataChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Service-based DNS client (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking
 * {@link DatagramChannel} wrapped in a {@link UdpDataChannel} is registered
 * with the service channel manager and driven by its selector — one bound
 * channel is reused across queries (the socket branch opens and closes a
 * channel per query). Responses arrive as datagram events and are matched to
 * the in-flight query by transaction ID, exactly as the socket branch does
 * (RFC 1035 §4.1: a stray datagram is never accepted as the answer). A
 * truncated response triggers the TCP fallback — a per-fallback
 * {@link PipelineByteTransport} connection exposed to the shared
 * {@link DnsTcpFraming} through a stream view.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var dns = DnsClientService.builder("8.8.8.8", 53)
 *     .timeout(Duration.ofSeconds(2))
 *     .build();
 * services.register(dns);
 * dns.connect(ctx);
 * DnsMessage response = dns.query(DnsMessage.query("example.com", RecordType.A));
 * }</pre>
 *
 * @since 0.1.0
 */
public final class DnsClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    // D-38 30 s policy scale for the E2E connect detector (the service
    // branch E2E suites run under full-graph --parallel CI load; the
    // 5 s value was below scale — same shape as the FtpClientService
    // constant; run 132310500806 proved the 5 s regime flaky for the
    // ldap demo's identical detector).
    private static final long CONNECT_WAIT_MS = 30_000;

    /** One-shot TCP exchange attempts: a failure BEFORE a full response
     *  (bare EOF — the server closed on its read/flush deadline with
     *  nothing on the wire; a mid-message truncation; a read or connect
     *  timeout) means the exchange produced nothing, so a fresh connection
     *  is safe to try — a DNS query is a pure read (idempotent) and the
     *  server has consumed nothing of ours it could double-answer. Bounded
     *  retries ride the 90 s server budget (D-38/D-39 scale, run
     *  134701147783: the 3000-exchange loop failed once with a bare EOF
     *  inside a ~3-min whole-machine stall window where the client's query
     *  write was starved past the server's read deadline — the retry, a
     *  few 90 s budgets later, finds a recovered selector). */
    private static final int TCP_EXCHANGE_ATTEMPTS = 3;

    /** Initial inbound ring of the one-shot TCP fallback transport
     *  (the default is 64 KB). DNS-over-TCP carries a ~60 B query and a
     *  ~1.5 KB bulk response (the 60-record truncation workload of
     *  {@code DnsOneShotTcpConnectRaceTest}); the ring grows on demand
     *  for a genuinely large response, so the 4 KB start only removes
     *  the 64 KB × ~3000-connection pre-allocation that OOMed the 1 g
     *  CI test worker (run 136373492986). */
    private static final int TCP_FALLBACK_RING_INITIAL = 4096;

    private final String host;
    private final int port;
    private final Duration timeout;

    private volatile InetSocketAddress server;
    private volatile UdpDataChannel udpChannel;
    private volatile DnsClientChannelHandler handler;
    /** In-flight queries: transaction ID → completion (RFC 1035 §4.1 ID match). */
    private final Map<Integer, CompletableFuture<DnsMessage>> pending = new ConcurrentHashMap<>();
    /** Per-fallback TCP connection names (the manager keys channels by service name). */
    private final AtomicInteger tcpFallbackIds = new AtomicInteger(0);

    /** Result of a DNS query operation. */
    public record DnsResult(boolean success, int recordCount) {
        public static DnsResult ok(int count) { return new DnsResult(true, count); }
        public static DnsResult error(String msg) { return new DnsResult(false, -1); }
    }

    DnsClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "DNS Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.timeout = builder.timeout != null ? builder.timeout : Duration.ofSeconds(5);
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            this.server = new InetSocketAddress(host, port);

            // The service owns the socket: non-blocking datagram channel,
            // driven by the channel manager's selector.
            // Family matched to the resolved target: a dual-stack wildcard
            // socket carrying single-stack loopback traffic loses response
            // datagrams on JDK 25 / Darwin 25.6 (WIP.md 2.4).
            var raw = DatagramChannel.open(
                    server.getAddress() instanceof java.net.Inet6Address
                            ? java.net.StandardProtocolFamily.INET6
                            : java.net.StandardProtocolFamily.INET);
            var udp = new UdpDataChannel(raw);
            udp.bind(new InetSocketAddress(0)); // wildcard, ephemeral port
            this.udpChannel = udp;

            this.handler = new DnsClientChannelHandler(this);
            ctx.registerChannel(this, udp, handler);
        } catch (IOException e) {
            throw new RuntimeException("DNS client connection failed: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null && udpChannel != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception ignored) {}
        pending.clear();
        transitionTo(ssg.legoflow.blocks.ProcessorState.STOPPED);
    }

    /** Returns the manager-driven datagram channel (after connect). */
    public UdpDataChannel getUdpChannel() { return udpChannel; }

    /**
     * Sends a query and returns the response — UDP first, TCP fallback on
     * truncation (same policy as the socket branch's {@code DnsClient}).
     *
     * @param query the query message (a transaction ID is taken from its header)
     * @return the response message
     * @throws IOException if the query times out or the connection fails
     * @since 0.3.0
     */
    public DnsMessage query(DnsMessage query) throws IOException {
        Objects.requireNonNull(query, "query must not be null");
        var udp = udpChannel;
        if (udp == null) {
            throw new IllegalStateException("connect() has not been called");
        }
        var future = new CompletableFuture<DnsMessage>();
        pending.put(query.header().id(), future);
        try {
            udp.sendTo(ByteBuffer.wrap(DnsCodec.encode(query)), server);
            try {
                DnsMessage response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                if (response.isTruncated()) {
                    return queryTcp(query);
                }
                return response;
            } catch (TimeoutException e) {
                throw new SocketTimeoutException(
                        "DNS query timed out after " + timeout.toMillis() + " ms");
            } catch (ExecutionException e) {
                throw e.getCause() instanceof IOException ioe ? ioe : new IOException(e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("DNS query interrupted", e);
        } finally {
            pending.remove(query.header().id(), future);
        }
    }

    /**
     * TCP fallback for truncated responses: a per-fallback pipeline
     * connection (registered under its own service name) exposed to the
     * shared framing through a stream view.
     */
    private DnsMessage queryTcp(DnsMessage query) throws IOException {
        var mgr = getServiceContext().getChannelManager();
        if (mgr == null) {
            throw new IllegalStateException("ChannelManager not configured — TCP fallback unavailable");
        }

        var queryBytes = DnsCodec.encode(query);
        IOException last = null;
        for (int attempt = 1; attempt <= TCP_EXCHANGE_ATTEMPTS; attempt++) {
            // A fresh connection per attempt — the previous one's channel
            // and transport are closed in the finally below.
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var dataChannel = new TcpDataChannel(socketChannel);
            var pipeline = new PipelineByteTransport(dataChannel, TCP_FALLBACK_RING_INITIAL);
            var svc = new TcpFallbackService(
                    "dns-" + getDescriptor().name() + "-tcp-" + tcpFallbackIds.incrementAndGet());
            var latch = new CountDownLatch(1);
            // DNS-over-TCP is one request/response per connection and the server
            // closes after the response — a clean EOF, not an error. The handler
            // therefore latches EOF (buffered response bytes stay deliverable;
            // the reader then gets -1 immediately) instead of closing the
            // transport, which would discard them and make the blocked reader
            // wait out the full query timeout (observed: "Stream read timed out
            // after 5000 ms" with the 996-byte response already in the ring).
            var tcpHandler = new ChannelHandler() {
                @Override
                public void onConnect(DataChannel channel) { latch.countDown(); }
                @Override
                public void onRead(DataChannel channel, ByteBuffer data) {
                    if (data != null && data.hasRemaining()) pipeline.onRead(channel, data);
                }
                @Override
                public void onWrite(DataChannel channel) { pipeline.onWrite(channel); }
                @Override
                public void onDisconnect(DataChannel channel) { pipeline.markEof(); }
                @Override
                public void onError(DataChannel channel, Throwable cause) { pipeline.markEof(); }
            };
            try {
                mgr.registerChannel(svc, dataChannel, tcpHandler);
                socketChannel.connect(server);
                if (!latch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    throw new SocketTimeoutException("DNS TCP fallback connect timeout: " + host + ":" + port);
                }
                var streams = new ByteTransportStreamAdapter(pipeline, timeout.toMillis());
                try {
                    return DnsCodec.decode(DnsTcpFraming.exchange(
                            streams.getInputStream(), streams.getOutputStream(), queryBytes));
                } finally {
                    streams.close();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("DNS TCP fallback interrupted", e);
            } catch (IOException e) {
                // No full response was produced — the exchange is retryable
                // (see TCP_EXCHANGE_ATTEMPTS).
                last = e;
            } finally {
                try { pipeline.close(); } catch (Exception ignored) {}
                try { socketChannel.close(); } catch (Exception ignored) {}
                try { mgr.unregisterChannel(svc); } catch (Exception ignored) {}
            }
        }
        throw new IOException("DNS TCP fallback failed after " + TCP_EXCHANGE_ATTEMPTS
                + " attempts: " + last.getMessage(), last);
    }

    /** Called by the channel handler when a response datagram arrives. */
    void onDatagram(DatagramPacketInfo packet) {
        byte[] data = packet.toByteArray();
        DnsMessage message;
        try {
            message = DnsCodec.decode(data);
        } catch (RuntimeException e) {
            // A datagram truncated on the wire (TC=1) is not decodable as a
            // whole — its tail is cut mid-record — but the 12-byte header is
            // intact. Recover it and deliver it, so the query falls back to
            // TCP instead of stalling until the deadline (RFC 1035 §4.2.2 —
            // the same recovery the socket branch does in UdpTransport).
            try {
                var header = DnsCodec.decodeHeader(data);
                if (!header.tc()) {
                    return; // undecodable non-truncated datagram — ignore
                }
                message = DnsMessage.builder().header(header).build();
            } catch (RuntimeException headerError) {
                return; // not even the header decodes — ignore
            }
        }
        var future = pending.get(message.header().id());
        if (future != null) {
            future.complete(message);
        }
        // Unknown ID: a stray datagram on this ephemeral port — never
        // accepted as an answer (RFC 1035 §4.1).
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        for (ByteBuffer buf : input) {
            try { if (buf != null && buf.hasRemaining()) processInboundData(buf); }
            catch (Exception e) { ctx.handleError(e); }
        }
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    private volatile Consumer<DnsResult> queryCallback;

    /** Sets a callback for queries delivered through the DP/DF path. */
    public void setQueryCallback(Consumer<DnsResult> cb) { this.queryCallback = cb; }

    private void processInboundData(ByteBuffer data) throws IOException {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        var response = query(DnsCodec.decode(bytes));
        if (queryCallback != null) {
            queryCallback.accept(DnsResult.ok(response.answers().size()));
        }
    }

    /**
     * Returns the channel handler for the manager pipeline (after connect).
     * Before {@code connect()} the handler is not yet wired.
     */
    public ChannelHandler createChannelHandler() {
        var h = handler;
        if (h == null) {
            throw new IllegalStateException("connect() has not been called — the channel handler is wired during connect");
        }
        return h;
    }

    /** Per-fallback TCP connection — its own identity in the channel manager. */
    private static final class TcpFallbackService extends AbstractService<ByteBuffer, ByteBuffer> {
        TcpFallbackService(String name) {
            super(ByteBuffer.class, ByteBuffer.class,
                    new ServiceDescriptor(name, "DNS TCP fallback", 100, List.of()));
        }

        @Override
        protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
            return new ByteBuffer[0];
        }

        @Override
        protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) {
            return new ByteBuffer[0];
        }
    }

    public static class Builder {
        private final String host; private final int port;
        private String name = "dns-client";
        private java.util.List<String> dependencies = new java.util.ArrayList<>();
        private int priority = 100;
        private Duration timeout;

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder timeout(Duration t) { this.timeout = t; return this; }
        public Builder dependencies(String... d) {
            java.util.List<String> list = new java.util.ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public DnsClientService build() { return new DnsClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
