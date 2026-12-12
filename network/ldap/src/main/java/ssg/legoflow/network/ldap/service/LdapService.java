package ssg.legoflow.network.ldap.service;

import ssg.legoflow.network.ldap.server.DirectoryBackend;
import ssg.legoflow.network.ldap.server.InMemoryDirectoryBackend;
import ssg.legoflow.blocks.Context;
import ssg.legoflow.blocks.ProcessorState;
import ssg.legoflow.service.AbstractService;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ServerDataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Service-based LDAP server (DP/DF/service branch, enforce_dpdf Phase 5).
 *
 * <p>The service owns the listening socket, driven by the channel
 * manager's selector — no virtual-thread accept loop of its own: bound,
 * non-blocking {@code ServerSocketChannel} wrapped in a
 * {@link ServerDataChannel}, the manager accepts each client connection
 * and drives it on the same selector. Per-client state (transport, codec
 * accumulator) is created idempotently by the
 * {@link LdapServerServiceHandler} (WIP.md D-16); the protocol dispatch
 * is the shared {@code LdapRequestDispatcher} — the identical mapping
 * the socket branch's {@code LdapServer} runs.
 *
 * <p>Pre-Phase-5 this class was a stub that started the socket-branch
 * {@code LdapServer} inside {@code doConnect} (plus a no-op CLIENT mode);
 * the rewrite is a public API change — {@code Mode}, {@code getServer()}
 * and the raw-data callback are gone, replaced by a real pipeline
 * server.
 *
 * @since 0.1.0
 */
public final class LdapService extends AbstractService<ByteBuffer, ByteBuffer> {

    private static final Logger LOG = LoggerFactory.getLogger(LdapService.class);

    private final String host;
    private final int port;
    private final DirectoryBackend backend;

    private volatile LdapServerServiceHandler handler;
    private volatile ServerDataChannel serverChannel;

    LdapService(Builder builder) {
        super(ByteBuffer.class, ByteBuffer.class,
            new ServiceDescriptor(builder.name, "LDAP Protocol Service", builder.priority, builder.dependencies));
        this.host = builder.host;
        this.port = builder.port;
        this.backend = builder.backend;
    }

    @Override
    protected void doConnect(ServiceContext ctx) {
        // NOTE: the base AbstractService.connect() has already transitioned
        // the processor to CONNECTING — do not transition again here.
        try {
            var ssc = ServerSocketChannel.open();
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            ssc.bind(new InetSocketAddress(host, port));
            ssc.configureBlocking(false);
            var server = new ServerDataChannel(ssc);
            this.serverChannel = server;
            ctx.registerServerChannel(this, server);
            var mgr = ctx.getChannelManager();
            mgr.getChannelPipeline(this).addLast(ensureHandler());
            LOG.info("LDAP service server listening on {}:{}", host, localPort());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "LDAP service failed to bind: " + host + ":" + port, e);
        }
    }

    @Override
    protected void doDisconnect(ServiceContext ctx) {
        var h = handler;
        if (h != null) {
            h.stopAll();
        }
        try {
            var mgr = ctx.getChannelManager();
            if (mgr != null) {
                mgr.unregisterServerChannel(this);
            }
        } catch (Exception e) {
            LOG.debug("Error unregistering LDAP server channel", e);
        }
        try {
            if (serverChannel != null) serverChannel.close();
        } catch (IOException ignored) {
        }
        serverChannel = null;
        handler = null;
        transitionTo(ProcessorState.STOPPED);
    }

    /** Lazily creates the per-client handler (also used by {@link #createChannelHandler}). */
    private LdapServerServiceHandler ensureHandler() {
        if (handler == null) {
            handler = new LdapServerServiceHandler(backend);
        }
        return handler;
    }

    /** The local port this server is bound to (after connect). */
    public int localPort() throws IOException {
        var server = serverChannel;
        if (server == null) throw new IllegalStateException("LDAP service not connected");
        return ((InetSocketAddress) server.getServerSocketChannel().getLocalAddress()).getPort();
    }

    /** Accepted client channels currently being served. */
    public Set<DataChannel> clients() {
        var h = handler;
        return h == null ? Set.of() : h.clientChannels();
    }

    /** The directory backend answers are served from. */
    public DirectoryBackend getBackend() { return backend; }

    @Override
    protected ByteBuffer[] convertToOutput(Context ctx, ByteBuffer... input) {
        // The protocol flows through the channel handlers, not consume();
        // an input buffer is a DP/DF composition hook (raw data received).
        return new ByteBuffer[0];
    }

    @Override
    protected ByteBuffer[] convertToInput(Context ctx, ByteBuffer... output) { return new ByteBuffer[0]; }

    public ChannelHandler createChannelHandler() {
        return ensureHandler();
    }

    public static class Builder {
        private final String host;
        private final int port;
        private DirectoryBackend backend = new InMemoryDirectoryBackend();
        private String name = "ldap";
        private List<String> dependencies = new ArrayList<>();
        private int priority = 100;

        public Builder(String host, int port) { this.host = host; this.port = port; }
        /** The directory backend to serve (in-memory by default). */
        public Builder backend(DirectoryBackend b) { this.backend = b; return this; }
        public Builder name(String n) { this.name = n; return this; }
        public Builder dependencies(String... d) {
            List<String> list = new ArrayList<>(this.dependencies);
            java.util.Collections.addAll(list, d); this.dependencies = list; return this;
        }
        public Builder priority(int p) { this.priority = p; return this; }
        public LdapService build() { return new LdapService(this); }
    }

    public static Builder builder(String host, int port) { return new Builder(host, port); }
}
