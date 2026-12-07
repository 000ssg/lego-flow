package ssg.legoflow.network.modbus.client.service;

import ssg.legoflow.network.modbus.client.ModbusClient;
import ssg.legoflow.network.modbus.client.ModbusConnection;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Service-based Modbus client (DP/DF/service branch, enforce_dpdf
 * Phase 7).
 *
 * <p>The service owns the channel, driven by the channel manager's
 * selector: non-blocking {@code SocketChannel} → {@link TcpDataChannel}
 * → {@link PipelineByteTransport} (enqueue-only writes — the selector
 * drains, re-queueing on backpressure, so a stalled server cannot pin
 * the caller). The protocol core is the shared {@link ModbusClient}:
 * {@code doConnect} wires it onto the transport's stream view through
 * the service module's {@link ByteTransportStreamAdapter} — the same
 * seam the socket branch uses (a {@code java.io} stream over the
 * connection), only the byte source differs. The adapter's
 * timeout/EOF contract mirrors {@code SO_TIMEOUT}: a read that times
 * out while the connection is open raises
 * {@code SocketTimeoutException} and returns {@code -1} only on true
 * EOF, so the core treats both branches identically.
 *
 * <p>Pre-Phase-7 this class was a stub that opened a blocking socket
 * {@code ModbusClient} inside {@code doConnect}; the rewrite is a
 * public API change (the fake {@code ModbusResult} callback is gone —
 * operations run on {@link #getClient()}).
 *
 * @since 0.1.0
 */
public final class ModbusClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(ModbusClientService.class);

    /** Default connect budget: a refused/unreachable server fails the connect instead of hanging it. */
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    /** Default per-read budget (the socket branch read unbounded — this is the service branch's bound). */
    public static final long DEFAULT_READ_TIMEOUT_MS = 30_000;

    private final String host;
    private final int port;
    private final int unitId;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;

    private volatile ModbusClient client;
    private volatile TcpDataChannel channel;
    private volatile PipelineByteTransport transport;
    private volatile ModbusClientChannelHandler handler;

    ModbusClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "Modbus Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.unitId = builder.unitId;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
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

            var handler = new ModbusClientChannelHandler(this);
            this.handler = handler;
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);

            ctx.registerChannel(this, ch, handler);

            // Async TCP connect, bounded wait.
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException(
                        "Modbus connect timeout after " + connectTimeoutMs + " ms: " + host + ":" + port);
            }
            var error = handler.takeConnectError();
            if (error != null) {
                if (transport.isOpen()) transport.close();
                throw new RuntimeException("Modbus connect failed: " + host + ":" + port, error);
            }

            // The shared protocol core attaches to the transport's stream
            // view; the selector thread feeds the ring, the caller thread
            // reads it (sync-primary design).
            var streams = new ByteTransportStreamAdapter(transport, readTimeoutMs);
            this.client = new ModbusClient(
                    new ModbusConnection(streams.getInputStream(), streams.getOutputStream(), streams),
                    unitId);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Modbus client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var c = client;
        if (c != null) {
            try {
                c.close(); // closes the stream view → the channel transport
            } catch (Exception e) {
                LOG.debug("Modbus client disconnect: {}", e.getMessage());
            }
            this.client = null;
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering Modbus client channel", e);
        }
        transport = null;
        channel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** The attached protocol core (after connect); the full Modbus operation surface. */
    public ModbusClient getClient() { return client; }

    /** The channel transport (after connect), for advanced use. */
    public PipelineByteTransport getTransport() { return transport; }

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
            handler = new ModbusClientChannelHandler(this);
        }
        return handler;
    }

    public static class Builder {
        private final String host; private final int port;
        private String name = "modbus-client";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;
        private int unitId = 1;
        private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private long readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        public Builder(String h, int p) { this.host = h; this.port = p; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        /** The default unit ID (the socket client's unit-1 default). */
        public Builder unitId(int id) { this.unitId = id; return this; }
        /** Bounded connect budget (a refused/unreachable server must fail, not hang). */
        public Builder connectTimeout(long ms) { this.connectTimeoutMs = ms; return this; }
        /** Per-read budget on the transport's stream view. */
        public Builder readTimeout(long ms) { this.readTimeoutMs = ms; return this; }
        public ModbusClientService build() { return new ModbusClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
