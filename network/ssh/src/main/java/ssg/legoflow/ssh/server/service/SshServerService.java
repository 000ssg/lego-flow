package ssg.legoflow.ssh.server.service;

import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.CommandFactory;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.ssh.server.SshServerConfig;
import ssg.legoflow.ssh.server.ShellFactory;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Service-based SSH server (DP/DF/service branch).
 *
 * <p>The service owns the socket lifecycle: a non-blocking server channel
 * driven by the service channel manager's selector accepts connections; each
 * accepted channel is wrapped in a pipeline transport, exposed to the
 * protocol core through a stream view, and handed to {@link SshServer} on
 * the server's virtual thread. The protocol logic is the same code the
 * socket branch uses — only where the bytes come from differs.
 *
 * <p>Usage within the service framework:
 * <pre>{@code
 * var ssh = SshServerService.builder("localhost", 2222)
 *     .hostKey(hostKey)
 *     .authenticator(authContext)
 *     .build();
 * services.register(ssh);
 * ssh.connect(ctx);
 * }</pre>
 *
 * @since 0.3.0
 */
public final class SshServerService extends AbstractService<ByteBuffer, ByteBuffer> {

    private final String bindAddress;
    private final int configuredPort;
    private final SshServer server;
    private final AtomicInteger connectionIds = new AtomicInteger(0);
    private volatile ServerDataChannel serverChannel;

    SshServerService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
                new ServiceDescriptor(builder.name, "SSH Server Service",
                        builder.priority, builder.dependencies));
        this.bindAddress = builder.bindAddress;
        this.configuredPort = builder.port;
        var config = SshServerConfig.builder()
                .port(builder.port)
                .bindAddress(builder.bindAddress)
                .maxConcurrentConnections(builder.maxConcurrentConnections)
                .build();
        this.server = new SshServer(config);
        this.server.setHostKey(builder.hostKey);
        if (builder.authContext != null) {
            this.server.setAuthenticator(builder.authContext);
        }
        if (builder.shellFactory != null) {
            this.server.setShellFactory(builder.shellFactory);
        }
        if (builder.commandFactory != null) {
            this.server.setCommandFactory(builder.commandFactory);
        }
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        try {
            // NOTE: the base AbstractService.connect() has already transitioned
            // the processor to CONNECTING — do not transition again here.
            // 1. The service owns the socket: non-blocking server channel
            var serverSocketChannel = ServerSocketChannel.open();
            serverSocketChannel.bind(new InetSocketAddress(bindAddress, configuredPort));
            this.serverChannel = new ServerDataChannel(serverSocketChannel);

            // 2. Register with the manager's selector; per-connection
            //    pipeline events go through the channel pipeline handler
            ctx.registerServerChannel(this, serverChannel);
            var pipeline = ctx.getChannelManager().getChannelPipeline(this);
            if (pipeline != null) {
                pipeline.addLast(createChannelHandler());
            }

            // 3. Protocol core without its own socket: external accept
            server.startExternalAccept();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("SSH server service failed to start", e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterServerChannel(this);
            }
        } catch (Exception ignored) {}
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (Exception ignored) {}
        try { server.close(); } catch (Exception ignored) {}
        transitionTo(ProcessorState.STOPPED);
    }

    /** Returns the port the service is listening on, or -1 before connect. */
    public int port() {
        return serverChannel != null
                ? serverChannel.getServerSocketChannel().socket().getLocalPort()
                : -1;
    }

    /** Returns the underlying protocol server. */
    public SshServer getServer() { return server; }

    /** Returns the next external connection id. */
    int nextConnectionId() { return connectionIds.incrementAndGet(); }

    /**
     * Converts input to output. In the service layer, this method is
     * intentionally empty because all data flow is handled through the
     * channel pipeline via {@code SshServerServiceHandler} callbacks; the
     * protocol thread consumes the pipeline transport's stream view.
     */
    @Override
    protected ByteBuffer[] convertToOutput(ssg.legoflow.blocks.Context ctx, ByteBuffer... input) {
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(ssg.legoflow.blocks.Context ctx, ByteBuffer... output) {
        return new ByteBuffer[0];
    }

    /** Creates the per-connection channel handler for the channel pipeline. */
    public ChannelHandler createChannelHandler() {
        return new SshServerServiceHandler(this);
    }

    /** Returns this service for handler lookup. */
    public SshServerService getService() { return this; }

    public static class Builder {
        private final int port;
        private String bindAddress = "0.0.0.0";
        private String name = "ssh-server";
        private List<String> dependencies = List.of();
        private int priority = 100;
        private int maxConcurrentConnections = 10;
        private SshKeyPair hostKey;
        private AuthContext authContext;
        private ShellFactory shellFactory;
        private CommandFactory commandFactory;

        public Builder(String bindAddress, int port) {
            this.bindAddress = bindAddress;
            this.port = port;
        }

        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) { this.dependencies = List.of(d); return this; }
        public Builder priority(int p) { this.priority = p; return this; }
        public Builder maxConcurrentConnections(int max) { this.maxConcurrentConnections = max; return this; }
        public Builder hostKey(SshKeyPair key) { this.hostKey = key; return this; }
        public Builder authenticator(AuthContext ctx) { this.authContext = ctx; return this; }
        public Builder shellFactory(ShellFactory factory) { this.shellFactory = factory; return this; }
        public Builder commandFactory(CommandFactory factory) { this.commandFactory = factory; return this; }

        public SshServerService build() {
            if (hostKey == null) {
                throw new IllegalStateException("hostKey is required");
            }
            if (authContext == null) {
                throw new IllegalStateException("authenticator is required");
            }
            return new SshServerService(this);
        }
    }

    public static Builder builder(String bindAddress, int port) {
        return new Builder(bindAddress, port);
    }
}
