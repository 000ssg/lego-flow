package ssg.legoflow.ssh.client.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Service-based SSH client adapter (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking channel created
 * here is driven by the service channel manager's selector, bytes flow into
 * a {@link PipelineByteTransport} ring buffer, and the protocol core
 * ({@link ssg.legoflow.ssh.client.SshClient}) runs over a stream view of
 * that transport on the calling (virtual) thread. The protocol logic is the
 * same code the socket branch uses — only where the bytes come from differs.
 *
 * @since 0.1.0
 */
public final class SshClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final long CONNECT_WAIT_MS = 5000;
    private static final long READ_TIMEOUT_MS = 10000;

    private final String host;
    private final int port;
    private volatile ssg.legoflow.ssh.client.SshClient client;
    private volatile PipelineByteTransport pipeline;
    private volatile Consumer<SshSessionResult> sessionCallback;

    /**
     * Teardown claim — exactly one of the two disconnect paths owns the
     * teardown. The two paths race by construction: an explicit
     * {@code disconnect()} closes the very channel whose death makes the
     * channel manager fire {@code SshClientChannelHandler.onDisconnect},
     * which calls {@code disconnect()} again from the selector thread while
     * this service still reports {@code isConnected()} (the base class
     * clears the flag only after {@code doDisconnect} returns). Without the
     * claim, the loser of the race throws StateTransitionException
     * (STOPPED → STOPPED) — surfaced to the caller on heavily loaded CI
     * runners where the scheduler flips the interleaving (run
     * 130048558049, macos-latest). STOPPED is terminal in the state
     * machine (no reconnect), so a one-shot claim cannot strand a second
     * lifecycle.
     */
    private final AtomicBoolean teardownClaimed = new AtomicBoolean(false);

    public record SshSessionResult(boolean success, String channel, ByteBuffer payload) {
        public static SshSessionResult ok(String ch, ByteBuffer data) { return new SshSessionResult(true, ch, data); }
        public static SshSessionResult error(String msg) { return new SshSessionResult(false, null, null); }
    }

    SshClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "SSH Client Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        try {
            // NOTE: the base AbstractService.connect() has already transitioned
            // the processor to CONNECTING — do not transition again here.
            // 1. The service owns the socket: non-blocking channel + DataChannel
            var socketChannel = SocketChannel.open();
            socketChannel.configureBlocking(false);
            var dataChannel = new TcpDataChannel(socketChannel);

            // 2. Pipeline transport: selector drives the channel, ring buffer
            //    holds the bytes for the protocol thread
            var pipeline = new PipelineByteTransport(dataChannel);
            this.pipeline = pipeline;

            // 3. Handler feeds the pipeline; latch on TCP connect
            var handler = new SshClientChannelHandler(this, pipeline);
            var latch = new CountDownLatch(1);
            handler.setConnectLatch(latch);
            ctx.registerChannel(this, dataChannel, handler);

            // 4. Async TCP connect, bounded wait
            socketChannel.connect(new InetSocketAddress(host, port));
            if (!latch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("SSH connection timeout: " + host + ":" + port);
            }

            // 5. The protocol core runs over a stream view of the pipeline —
            //    identical handshake to the socket branch
            var streams = new ByteTransportStreamAdapter(pipeline, READ_TIMEOUT_MS);
            var transport = new ssg.legoflow.ssh.transport.SshTransport(
                    streams.getInputStream(), streams.getOutputStream(), streams, false);
            this.client = new ssg.legoflow.ssh.client.SshClient();
            client.connect(transport);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("SSH client service failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        if (!teardownClaimed.compareAndSet(false, true)) {
            return; // a racing teardown (explicit vs channel-handler auto) already owns it
        }
        if (client != null) {
            try { client.disconnect(); } catch (Exception ignored) {}
        }
        var p = pipeline;
        if (p != null) {
            try { p.close(); } catch (Exception ignored) {}
        }
        transitionTo(ssg.legoflow.blocks.ProcessorState.STOPPED);
    }

    public ssg.legoflow.ssh.client.SshClient getClient() { return client; }
    public void setSessionCallback(Consumer<SshSessionResult> cb) { this.sessionCallback = cb; }

    /** Returns the pipeline transport (after connect), for advanced use. */
    public PipelineByteTransport getPipeline() { return pipeline; }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // Inbound data is consumed by the protocol thread through the
        // pipeline's stream view; the DP/DF path only surfaces results.
        for (ByteBuffer buf : input) {
            try { if (buf != null && buf.hasRemaining()) processInbound(buf); }
            catch (Exception e) { ctx.handleError(e); }
        }
        return new ByteBuffer[0];
    }

    @Override protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    private void processInbound(ByteBuffer data) {
        if (sessionCallback != null) sessionCallback.accept(SshSessionResult.ok("default", data.asReadOnlyBuffer()));
    }

    /**
     * Creates the channel handler. Before {@code connect()} this returns a
     * placeholder (the wired handler with the pipeline is created during
     * {@code doConnect} and registered with the channel manager).
     */
    public ChannelHandler createChannelHandler() {
        var p = pipeline;
        if (p != null) {
            return new SshClientChannelHandler(this, p);
        }
        throw new IllegalStateException("connect() has not been called — the channel handler is wired during connect");
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "ssh-client";
        private List<String> dependencies = List.of();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public SshClientService build() { return new SshClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
