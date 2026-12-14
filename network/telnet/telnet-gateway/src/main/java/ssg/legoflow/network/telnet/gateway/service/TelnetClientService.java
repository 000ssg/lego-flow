package ssg.legoflow.network.telnet.gateway.service;

import ssg.legoflow.network.telnet.base.TelnetCommand;
import ssg.legoflow.network.telnet.base.TelnetConnection;
import ssg.legoflow.network.telnet.negotiation.GatewayNegotiator;
import ssg.legoflow.network.telnet.negotiation.OptionNegotiator;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Service-based telnet client (DP/DF/service branch, enforce_dpdf
 * Phase 8).
 *
 * <p>The service owns the channel, driven by the channel manager's
 * selector: non-blocking {@code SocketChannel} → {@link TcpDataChannel}
 * → {@link PipelineByteTransport} (enqueue-only writes — the selector
 * drains, re-queueing on backpressure, so a stalled server cannot pin
 * the caller). The protocol core is the shared, transport-agnostic
 * {@link TelnetConnection} (telnet-base) — the same instance the
 * socket-branch {@code TelnetClient} wires onto its socket:
 * {@code doConnect} feeds it from the transport's ring (via the
 * channel handler's {@code onRead}) and routes its writes back through
 * the transport — no reader thread of its own, no stream view.
 *
 * <p>The capability surface mirrors {@code TelnetClient}: application
 * data callbacks, auto-negotiation through an {@link OptionNegotiator},
 * send/sendNegotiate/DM — plus a bounded read on the transport
 * ({@code readTimeout}) where the socket client's reader runs with
 * {@code SO_TIMEOUT} 30 s.
 *
 * @since 0.2.0
 */
public final class TelnetClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(TelnetClientService.class);

    /** Default connect budget (mirrors the socket client's builder default). */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    /** Default per-read budget (mirrors the socket client's SO_TIMEOUT of 30 s). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 30_000;

    private final String host;
    private final int port;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;
    private final OptionNegotiator negotiator;

    private volatile TelnetConnection connection;
    private volatile TcpDataChannel channel;
    private volatile PipelineByteTransport transport;
    private volatile TelnetClientChannelHandler handler;

    private final List<Consumer<byte[]>> dataCallbacks = new CopyOnWriteArrayList<>();
    private final List<Consumer<TelnetCommand>> commandCallbacks = new CopyOnWriteArrayList<>();
    private final List<Consumer<TelnetConnection.SubnegotiationEvent>> subnegotiationCallbacks =
            new CopyOnWriteArrayList<>();

    TelnetClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "Telnet Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
        this.negotiator = builder.negotiator;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var ch = new TcpDataChannel(socketChannel);
            var transport = new PipelineByteTransport(ch);
            this.channel = ch;
            this.transport = transport;

            var handler = new TelnetClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);

            ctx.registerChannel(this, ch, handler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "Telnet connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("Telnet connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core is wired onto the transport — the
            // identical wiring the socket-branch TelnetClient runs (auto-
            // negotiation, data callbacks), only the byte source differs:
            // the selector thread feeds the ring, this thread reads it.
            var conn = TelnetConnection.builder()
                    .writer(bytes -> transport.send(ByteBuffer.wrap(bytes)))
                    .onData(data -> {
                        for (Consumer<byte[]> cb : dataCallbacks) {
                            try { cb.accept(data); }
                            catch (Exception e) { LOG.warn("Telnet data callback error: {}", e.getMessage()); }
                        }
                    })
                    .onCommand(cmd -> {
                        for (Consumer<TelnetCommand> cb : commandCallbacks) {
                            try { cb.accept(cmd); }
                            catch (Exception e) { LOG.warn("Telnet command callback error: {}", e.getMessage()); }
                        }
                    })
                    .onNegotiate((cmd, opt) -> {
                        // Same decision + wire bytes as TelnetClient:
                        // IAC, command code, option — no escaping needed.
                        TelnetCommand response = negotiator.negotiate(cmd, opt);
                        if (!response.equals(cmd)) {
                            transport.send(ByteBuffer.wrap(
                                    new byte[]{(byte) 0xFF, (byte) response.code(), (byte) opt}));
                        }
                    })
                    .onSubnegotiation(evt -> {
                        for (Consumer<TelnetConnection.SubnegotiationEvent> cb : subnegotiationCallbacks) {
                            try { cb.accept(evt); }
                            catch (Exception e) { LOG.warn("Telnet subnegotiation callback error: {}", e.getMessage()); }
                        }
                    })
                    .build();
            this.connection = conn;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Telnet client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = connection;
        if (c != null) {
            this.connection = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering telnet client channel", e);
        }
        var t = transport;
        if (t != null) {
            try {
                if (t.isOpen()) t.close();
            } catch (Exception e) {
                LOG.debug("Error closing telnet client transport: {}", e.getMessage());
            }
        }
        transport = null;
        channel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** The shared protocol core (after connect) — the full Telnet session surface. */
    public TelnetConnection getConnection() { return connection; }

    /** The channel transport (after connect), for advanced use. */
    public PipelineByteTransport getTransport() { return transport; }

    /** The option negotiator driving auto-negotiation. */
    public OptionNegotiator negotiator() { return negotiator; }

    /** Send application data to the peer (IAC auto-escaped). */
    public void send(byte[] data) {
        var conn = connection;
        if (conn == null) throw new IllegalStateException("Telnet client service not connected");
        conn.send(data);
    }

    /** Send a string (UTF-8, IAC auto-escaped). */
    public void send(String text) {
        var conn = connection;
        if (conn == null) throw new IllegalStateException("Telnet client service not connected");
        conn.send(text);
    }

    /** Send a single-byte telnet command (NOP, DM, BRK, IP, AO, AYT, EC, EL, GA). */
    public void sendCommand(TelnetCommand command) {
        var conn = connection;
        if (conn == null) throw new IllegalStateException("Telnet client service not connected");
        conn.sendCommand(command);
    }

    /** Send a negotiation command (WILL, WONT, DO, DONT). */
    public void sendNegotiate(TelnetCommand command, int option) {
        var conn = connection;
        if (conn == null) throw new IllegalStateException("Telnet client service not connected");
        conn.sendNegotiate(command, option);
    }

    /** Send a subnegotiation (SB...SE). */
    public void sendSubnegotiation(int option, byte[] data) {
        var conn = connection;
        if (conn == null) throw new IllegalStateException("Telnet client service not connected");
        conn.sendSubnegotiation(option, data);
    }

    /** Register a callback for received application data. */
    public void onData(Consumer<byte[]> callback) { dataCallbacks.add(callback); }

    /** Register a callback for single-byte protocol commands. */
    public void onCommand(Consumer<TelnetCommand> callback) { commandCallbacks.add(callback); }

    /** Register a callback for subnegotiations (SB...SE). */
    public void onSubnegotiation(Consumer<TelnetConnection.SubnegotiationEvent> callback) {
        subnegotiationCallbacks.add(callback);
    }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    public ChannelHandler createChannelHandler() {
        if (handler == null) {
            handler = new TelnetClientChannelHandler(this);
        }
        return handler;
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "telnet-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
        private OptionNegotiator negotiator = new GatewayNegotiator();

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        /** Bounded connect budget (a refused/unreachable server must fail, not hang). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }
        /** Per-read budget on the transport (the socket client runs SO_TIMEOUT 30 s). */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }
        /** Custom negotiator (default {@link GatewayNegotiator}, like the socket client). */
        public Builder negotiator(OptionNegotiator negotiator) { this.negotiator = negotiator; return this; }
        public TelnetClientService build() { return new TelnetClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
