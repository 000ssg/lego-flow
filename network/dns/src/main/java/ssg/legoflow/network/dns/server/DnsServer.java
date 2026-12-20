package ssg.legoflow.network.dns.server;

import ssg.legoflow.network.dns.protocol.*;
import ssg.legoflow.network.dns.transport.DnsTcpFraming;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
/**
 * DNS server supporting both UDP and TCP transports.
 *
 * <p>Uses virtual threads for handling concurrent requests. Delegates
 * query handling to a {@link DnsHandler} implementation, which can be
 * an {@link AuthoritativeZone} or a custom handler.
 *
 * <p>Transport branches: {@link #start()} opens the server's own
 * {@code DatagramChannel}/{@code ServerSocket} (socket branch). The
 * DP/DF/service branch uses this class as the <b>transport-agnostic
 * protocol core without {@code start()}</b> — the channel manager drives
 * a {@code UdpDataChannel}/{@code ServerDataChannel} and feeds the same
 * cores: {@link #handleUdpQuery(byte[], SocketAddress, DnsResponseSink)}
 * and {@link #handleTcpExchange}. Only where the bytes come from differs.
 *
 * @since 0.1.0
 */
public final class DnsServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DnsServer.class);

    private final InetSocketAddress bindAddress;
    private final DnsHandler handler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong queriesReceived = new AtomicLong();
    private final AtomicLong responsesSent = new AtomicLong();
    private final Map<DnsName, AuthoritativeZone> zones = new ConcurrentHashMap<>();

    private DatagramChannel udpChannel;
    private ServerSocket tcpSocket;
    private ExecutorService executor;
    private Thread udpThread;
    private Thread tcpThread;

    /**
     * Creates a DNS server.
     *
     * @param bindAddress the address to bind to
     * @param handler     the query handler
     * @since 0.1.0
     */
    public DnsServer(InetSocketAddress bindAddress, DnsHandler handler) {
        this.bindAddress = Objects.requireNonNull(bindAddress);
        this.handler = Objects.requireNonNull(handler);
    }

    /**
     * Creates a DNS server with a zone-based handler.
     *
     * @param bindAddress the address to bind to
     * @since 0.1.0
     */
    public DnsServer(InetSocketAddress bindAddress) {
        this.bindAddress = Objects.requireNonNull(bindAddress);
        this.handler = this::handleWithZones;
    }

    /**
     * Adds an authoritative zone to the server.
     *
     * @param zone the zone to add
     * @since 0.1.0
     */
    public void addZone(AuthoritativeZone zone) {
        zones.put(zone.origin(), zone);
    }

    /**
     * Starts the server on both UDP and TCP.
     *
     * @throws IOException if the server cannot start
     * @since 0.1.0
     */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Server already running");
        }

        executor = Executors.newVirtualThreadPerTaskExecutor();

        // Start UDP first, then pin TCP to the port UDP actually got: with a
        // port-0 request each bind to the original address would land on a
        // DIFFERENT kernel-assigned ephemeral port, leaving the TCP listener
        // unreachable through boundAddress() (observed: client TCP fallback
        // connect-refused against a self-started test server).
        //
        // The UDP→TCP bind pair is not atomic: under parallel load another
        // socket can take the UDP-allocated port for TCP in the gap between
        // the two binds (observed: BindException in start() on a Windows CI
        // runner, run 129734488109). Retry the whole pair with a fresh
        // kernel-assigned port; the vthreads start only after BOTH binds
        // succeeded so no loop ever runs against a doomed channel. The
        // retries carry a growing backoff (bindBackoff) — on the windows
        // agent three immediate retries collided in a row under part-c
        // parallel load (run 134111499609): the contention window outlives
        // an immediate re-bind, so the next attempt needs the sibling's
        // allocation to settle first.
        IOException last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            if (attempt > 1) {
                bindBackoff(attempt);
            }
            DatagramChannel udp = null;
            ServerSocket tcp = null;
            try {
                udp = DatagramChannel.open();
                udp.bind(bindAddress);
                var bound = (InetSocketAddress) udp.getLocalAddress();
                tcp = new ServerSocket();
                // Same port as UDP (wildcard preserved when the request was wildcard)
                tcp.bind(new InetSocketAddress(bound.getAddress(), bound.getPort()));
                udpChannel = udp;
                tcpSocket = tcp;
                LOG.info("DNS server listening on UDP+TCP {}", bound);
                udpThread = Thread.ofVirtual().name("dns-udp").start(this::udpLoop);
                tcpThread = Thread.ofVirtual().name("dns-tcp").start(this::tcpLoop);
                return;
            } catch (BindException e) {
                last = e;
                LOG.warn("DNS server bind contention, attempt {}: {}", attempt, e.toString());
                closeQuietly(udp);
                closeQuietly(tcp);
            } catch (IOException e) {
                closeQuietly(udp);
                closeQuietly(tcp);
                failStart(e);
            }
        }
        failStart(last);
    }

    /**
     * Growing backoff before bind retry {@code attempt} (2..5): 100, 250,
     * 500, 1000 ms — see the retry loop in {@link #start()}. Package-visible
     * so the service branch's {@link DnsServerService} retry loop carries the
     * same schedule.
     */
    static void bindBackoff(int attempt) throws IOException {
        long ms = switch (attempt) {
            case 2 -> 100;
            case 3 -> 250;
            case 4 -> 500;
            default -> 1000;
        };
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted during DNS bind retry", e);
        }
    }

    /**
     * Rolls back a failed start so a subsequent {@link #start()} can retry
     * cleanly: the running flag is cleared and the executor is shut down
     * (no channel was published, so there is nothing else to release).
     */
    private void failStart(IOException e) throws IOException {
        running.set(false);
        executor.shutdownNow();
        throw e;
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

    /**
     * Returns the actual bound address (useful when binding to port 0).
     *
     * @return the bound address, or {@code null} if not started
     * @since 0.1.0
     */
    public InetSocketAddress boundAddress() {
        if (udpChannel != null) {
            try {
                return (InetSocketAddress) udpChannel.getLocalAddress();
            } catch (IOException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Returns the number of queries received.
     *
     * @return the query count
     * @since 0.1.0
     */
    public long queriesReceived() {
        return queriesReceived.get();
    }

    /**
     * Returns the number of responses sent.
     *
     * @return the response count
     * @since 0.1.0
     */
    public long responsesSent() {
        return responsesSent.get();
    }

    /**
     * Returns whether the server is running.
     *
     * @return {@code true} if running
     * @since 0.1.0
     */
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public void close() throws IOException {
        if (!running.compareAndSet(true, false)) return;

        LOG.info("Stopping DNS server");

        if (udpChannel != null) udpChannel.close();
        if (tcpSocket != null) tcpSocket.close();
        if (executor != null) executor.shutdownNow();

        if (udpThread != null) udpThread.interrupt();
        if (tcpThread != null) tcpThread.interrupt();
    }

    private void udpLoop() {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        while (running.get()) {
            try {
                buf.clear();
                SocketAddress sender = udpChannel.receive(buf);
                buf.flip();
                byte[] data = new byte[buf.remaining()];
                buf.get(data);

                executor.submit(() -> {
                    try {
                        handleUdpQuery(data, sender, this::sendUdp);
                    } catch (IOException e) {
                        LOG.error("Error sending UDP response to {}", sender, e);
                    }
                });
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("UDP receive error", e);
                }
            }
        }
    }

    /**
     * Query → response message, shared by both transport branches.
     *
     * <p>Never goes silent — RFC 1035 requires a server that cannot
     * process a query to still answer (SERVFAIL). Silence makes the
     * client burn its entire query budget waiting (observed in CI
     * 128510470262: macos DnsLookupTest timed out on an in-process
     * loopback query).
     *
     * @param query  the decoded query message
     * @param sender the query's sender address
     * @return the response message (SERVFAIL when the handler fails)
     * @since 0.3.0
     */
    public DnsMessage respondTo(DnsMessage query, SocketAddress sender) {
        try {
            return handler.handle(query, sender);
        } catch (Exception e) {
            LOG.error("Error handling DNS query from {}", sender, e);
            return DnsMessage.builder()
                    .id(query.header().id())
                    .qr(true)
                    .ra(true)
                    .rCode(ResponseCode.SERVFAIL)
                    .build();
        }
    }

    /**
     * UDP branch core, shared by both transport branches: count → decode →
     * {@link #respondTo} (SERVFAIL on failure) → truncation → TC response →
     * encode → {@code sink}. The socket branch passes a sink over its own
     * {@code DatagramChannel}; the service branch one over the manager-driven
     * {@code UdpDataChannel}.
     *
     * @param data   the raw query datagram
     * @param sender the query's sender address
     * @param sink   where the encoded response goes
     * @throws IOException if the response cannot be sent
     * @since 0.3.0
     */
    public void handleUdpQuery(byte[] data, SocketAddress sender, DnsResponseSink sink) throws IOException {
        queriesReceived.incrementAndGet();
        DnsMessage response;
        try {
            response = respondTo(DnsCodec.decode(data), sender);
        } catch (Exception e) {
            // Malformed header — cannot even build a query; answer with the
            // raw-byte transaction ID (see respondTo's silence rationale).
            LOG.error("Error handling UDP query from {}", sender, e);
            int id = data.length >= 2 ? ((data[0] & 0xFF) << 8) | (data[1] & 0xFF) : 0;
            response = DnsMessage.builder()
                    .id(id)
                    .qr(true)
                    .ra(true)
                    .rCode(ResponseCode.SERVFAIL)
                    .build();
        }

        byte[] responseData = DnsCodec.encode(response);

        // Check truncation for UDP
        if (responseData.length > DnsCodec.MAX_UDP_SIZE) {
            response = DnsMessage.builder()
                    .header(response.header().toBuilder()
                            .tc(true)
                            .anCount(0).nsCount(0).arCount(0)
                            .build())
                    .questions(response.questions())
                    .build();
            responseData = DnsCodec.encode(response);
        }

        sink.send(responseData, sender);
        responsesSent.incrementAndGet();
    }

    private void sendUdp(byte[] data, SocketAddress to) throws IOException {
        udpChannel.send(ByteBuffer.wrap(data), to);
    }

    private void tcpLoop() {
        while (running.get()) {
            try {
                Socket client = tcpSocket.accept();
                executor.submit(() -> handleTcpClient(client));
            } catch (IOException e) {
                if (running.get()) {
                    LOG.error("TCP accept error", e);
                }
            }
        }
    }

    /**
     * TCP branch core, shared by both transport branches: one
     * request/response per connection over the 2-byte length-prefix
     * framing ({@link DnsTcpFraming}).
     * The socket branch passes the accepted socket's streams; the service
     * branch the pipeline transport's stream view.
     *
     * @param in    stream to read the query from
     * @param out   stream to write the response to
     * @param peer  the client's address
     * @throws IOException on read/write failure or a malformed query
     * @since 0.3.0
     */
    public void handleTcpExchange(InputStream in, OutputStream out, SocketAddress peer) throws IOException {
        byte[] data = DnsTcpFraming.read(in);
        queriesReceived.incrementAndGet();

        DnsMessage query = DnsCodec.decode(data);
        DnsMessage response = respondTo(query, peer);
        byte[] responseData = DnsCodec.encode(response);

        DnsTcpFraming.write(out, responseData);
        responsesSent.incrementAndGet();
    }

    private void handleTcpClient(Socket client) {
        try (client) {
            handleTcpExchange(client.getInputStream(), client.getOutputStream(), client.getRemoteSocketAddress());
        } catch (Exception e) {
            LOG.error("Error handling TCP client", e);
        }
    }

    private DnsMessage handleWithZones(DnsMessage query, SocketAddress sender) {
        if (query.questions().isEmpty()) {
            return DnsMessage.responseFor(query, ResponseCode.FORMERR).build();
        }

        DnsQuestion q = query.questions().get(0);

        // Find the best matching zone
        DnsName name = q.name();
        while (!name.isRoot()) {
            AuthoritativeZone zone = zones.get(name);
            if (zone != null) {
                return zone.handleQuery(query);
            }
            name = name.parent();
        }

        return DnsMessage.responseFor(query, ResponseCode.REFUSED).build();
    }
}
