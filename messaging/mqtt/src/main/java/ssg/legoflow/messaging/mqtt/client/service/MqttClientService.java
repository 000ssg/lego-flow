package ssg.legoflow.messaging.mqtt.client.service;

import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
/** Service-based MQTT client adapter for DP/DF composition. */
public final class MqttClientService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(MqttClientService.class);

    private final String host;
    private final int port;
    private final String name;
    private volatile ssg.legoflow.messaging.mqtt.client.MqttClient client;
    private volatile Consumer<MqttResult> messageCallback;

    /**
     * Teardown claim — the channel handler's onDisconnect (selector thread)
     * and an explicit disconnect() (caller thread) can both reach
     * doDisconnect while the service still reports connected: the explicit
     * path closes the very channel whose death triggers the handler.
     * Exactly one teardown may run; the loser is a no-op, not a
     * StateTransitionException (STOPPED is terminal — no reconnect).
     * Same fix as SshClientService (CI run 130048558049).
     */
    private final AtomicBoolean teardownClaimed = new AtomicBoolean(false);

    public record MqttResult(boolean success, String topic, ByteBuffer payload) {
        public static MqttResult ok(String topic, ByteBuffer data) { return new MqttResult(true, topic, data); }
        public static MqttResult error(String msg) { return new MqttResult(false, null, null); }
    }

    MqttClientService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "MQTT Client Service",
                        builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.name = builder.name;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        try {
            // NOTE: the base AbstractService.connect() has already transitioned the
            // processor to CONNECTING. We must NOT transition again here — that is an
            // illegal CONNECTING -> CONNECTING transition.
            // 1. Open non-blocking socket
            var socketChannel = java.nio.channels.SocketChannel.open();
            socketChannel.configureBlocking(false);
            var dataChannel = new ssg.legoflow.service.channel.TcpDataChannel(socketChannel);

            // 2. Create transport and handler
            var transport = new ssg.legoflow.messaging.mqtt.transport.MqttPipelineTransport(dataChannel);
            var handler = new MqttClientChannelHandler(this, transport);
            var latch = new java.util.concurrent.CountDownLatch(1);
            handler.setConnectLatch(latch);

            // 3. Register channel with manager + handler
            ctx.registerChannel(this, dataChannel, handler);

            // 4. Start async connect
            socketChannel.connect(new java.net.InetSocketAddress(host, port));

            // 5. Wait for TCP connect
            if (!latch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("MQTT connection timeout: " + host + ":" + port);
            }

            // 6. Create client with transport and trigger MQTT connect
            var config = ssg.legoflow.messaging.mqtt.client.MqttClientConfig.defaults()
                    .clientId("mqtt-" + name).build();
            this.client = new ssg.legoflow.messaging.mqtt.client.MqttClient(config, transport);
            client.connect().join();

            LOG.info("MQTT client connected to {}:{}", host, port);
        } catch (Exception e) {
            throw new RuntimeException("MQTT client failed to connect: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        if (!teardownClaimed.compareAndSet(false, true)) {
            return; // a racing teardown (explicit vs channel-handler auto) already owns it
        }
        if (client != null) {
            try { client.disconnect(); } catch (Exception ignored) {}
            try { client.close(); } catch (Exception ignored) {}
        }
        // Unregister the primary channel from the manager. The manager's
        // 1:1 maps are keyed by descriptor name; a disconnect that leaves
        // the entry in place makes the next same-name connect fail the
        // SelectableChannelManager collision guard (or, pre-guard, silently
        // cross-wire event pipelines). Synchronous on the caller thread —
        // after this returns the name is free for reuse. Same pattern as
        // StompClientService/XmppClientService (CI 138133924006,
        // MqttMosquittoInteropTest: the leak made the second test's
        // connect of a PER_CLASS shared manager hit the guard).
        if (ctx != null) {
            var mgr = ctx.getChannelManager();
            if (mgr != null) mgr.unregisterChannel(this);
        }
        transitionTo(ProcessorState.STOPPED);
    }

    public ssg.legoflow.messaging.mqtt.client.MqttClient getClient() { return client; }
    public void setMessageCallback(Consumer<MqttResult> cb) { this.messageCallback = cb; }

    /**
     * Converts input to output. In the service layer, this method is intentionally empty
     * because all data flow is handled through the transport pipeline via {@code ChannelHandler}
     * callbacks ({@code onRead}, {@code onWrite}). The service layer owns the socket lifecycle
     * and delegates all protocol processing to the transport and core classes.
     */
    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        for (ByteBuffer buf : input) {
            try { if (buf != null && buf.hasRemaining()) processInbound(buf); }
            catch (Exception e) { ctx.handleError(e); }
        }
        return new ByteBuffer[0];
    }

    @Override protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    private void processInbound(ByteBuffer data) {
        if (messageCallback != null) messageCallback.accept(MqttResult.ok("mqtt", data.asReadOnlyBuffer()));
    }

    public static class Builder {
        private final String host;
        private final int port;
        private String name = "mqtt-client";
        private List<String> dependencies = List.of();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public MqttClientService build() { return new MqttClientService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
