package ssg.legoflow.network.dns.server;

import ssg.legoflow.network.dns.client.DnsClientService;
import ssg.legoflow.network.dns.protocol.DnsMessage;
import ssg.legoflow.network.dns.protocol.DnsRecord;
import ssg.legoflow.network.dns.protocol.RecordType;
import ssg.legoflow.network.dns.protocol.ResponseCode;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

/**
 * L4 service-branch interop tests: a service-branch {@link DnsClientService}
 * against a service-branch {@link DnsServerService} — both driven by their
 * own {@link SelectableChannelManager} selectors, sharing only the branch-
 * agnostic protocol cores. Covers the UDP happy path, the RFC 1035
 * truncation fallback through the manager-driven accept path, and the
 * zone-miss (REFUSED) answer.
 */
@Timeout(60)
class DnsServerServiceEndToEndTest {

    private static final int BULK_RECORDS = 60;

    private DnsServerService server;
    private SelectableChannelManager serverManager;
    private DefaultServiceContext serverCtx;
    private int port;

    @BeforeEach
    void startServer() {
        var zone = AuthoritativeZone.create("example.com", "ns1.example.com",
                "admin.example.com", 1L, 3600, 900, 604800, 86400);
        zone.addRecord(DnsRecord.of("example.com.", 3600, ARecord.of("93.184.216.34")));
        // Many A records: the answer section exceeds the 512-byte UDP limit,
        // so the server answers TC and the client must fall back to TCP.
        for (int i = 0; i < BULK_RECORDS; i++) {
            zone.addRecord(DnsRecord.of("bulk.example.com.", 300,
                    ARecord.of("10.0." + (i / 250) + "." + (i % 250))));
        }
        serverCtx = new DefaultServiceContext(ServiceUser.anonymous());
        var ctx = serverCtx;
        serverManager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", serverManager);
        serverManager.startEventLoop();
        server = DnsServerService.builder("localhost", 0)
                .name("eval-dns-server")
                .zones(zone)
                .build();
        server.connect(ctx);
        port = server.port();
        assertThat(port).isPositive();
    }

    @AfterEach
    void stopServer() throws Exception {
        if (server != null && serverCtx != null) {
            server.disconnect(serverCtx);
        }
        if (serverManager != null) {
            serverManager.stopEventLoop();
            serverManager.close();
        }
    }

    private record ClientRig(DefaultServiceContext ctx,
                             SelectableChannelManager manager, DnsClientService service)
            implements AutoCloseable {
        @Override
        public void close() throws Exception {
            if (service.isConnected()) {
                try { service.disconnect(ctx); } catch (Exception ignored) {}
            }
            manager.stopEventLoop();
            manager.close();
        }
    }

    private ClientRig clientRig() {
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        var manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
        var service = DnsClientService.builder("localhost", port)
                .timeout(Duration.ofSeconds(30))
                .name("eval-dns-client")
                .build();
        return new ClientRig(ctx, manager, service);
    }

    @Test
    void serviceServerAnswersUdpQueries() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("example.com.", RecordType.A));

            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).isNotEmpty();
            assertThat(response.answers().get(0).type()).isEqualTo(RecordType.A);
            assertThat(server.queriesReceived()).isGreaterThanOrEqualTo(1);
            assertThat(server.responsesSent()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void serviceServerHandlesTcpFallbackOnTruncation() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(DnsMessage.query("bulk.example.com.", RecordType.A));

            assertThat(response.header().tc()).isFalse();
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.answers()).hasSize(BULK_RECORDS);
        }
    }

    @Test
    void serviceServerRefusesUnknownZone() throws Exception {
        try (var rig = clientRig()) {
            rig.service().connect(rig.ctx());

            var response = rig.service().query(
                    DnsMessage.query("nowhere.example.org.", RecordType.A));

            assertThat(response.header().rCode()).isEqualTo(ResponseCode.REFUSED);
            assertThat(response.answers()).isEmpty();
        }
    }

    /**
     * Pins BOTH arms of the handler's accepted-channel close
     * ({@code closeAcceptedChannel}, added with run 136373492986): the
     * manager's EOF path cancels the selection key but never closes the
     * accepted socket, so the one-shot server closes it in
     * {@code onDisconnect} — a healthy accepted socket is closed
     * deterministically, and a failing close is contained without
     * touching the per-connection transport map (D-55: the catch arm
     * has no E2E stimulus that reaches it, so it is pinned directly —
     * the dns coverage floor lives on a stable line set).
     */
    @Test
    void onDisconnectClosesAcceptedChannelAndContainsCloseFailure() throws Exception {
        var handler = new DnsServerServiceHandler(server);

        // Healthy arm: a connected (accepted) socket is closed by the
        // disconnect — the socket that would otherwise sit open until
        // the GC cleaner ran.
        var listener = ServerSocketChannel.open().bind(new InetSocketAddress("localhost", 0));
        var client = SocketChannel.open();
        try {
            client.connect(listener.getLocalAddress());
            var accepted = listener.accept();
            var good = new TcpDataChannel(accepted);
            handler.onDisconnect(good);
            assertThat(accepted.isOpen())
                    .as("accepted socket closed by onDisconnect").isFalse();

            // Failing arm: a close that throws is contained, and the
            // transport map stays intact for the next connection.
            var failing = new TcpDataChannel(new FailingCloseSocketChannel());
            assertThatCode(() -> handler.onDisconnect(failing))
                    .as("close failure is contained").doesNotThrowAnyException();
            var second = new TcpDataChannel(new FailingCloseSocketChannel());
            assertThatCode(() -> handler.onDisconnect(second))
                    .as("map intact for the next connection").doesNotThrowAnyException();
        } finally {
            client.close();
            listener.close();
        }
    }

    /**
     * Minimal "connected" socket whose {@code close()} fails — drives
     * the handler's close-failure containment arm deterministically.
     * JDK 25: {@code close()} is final in the SPI base and delegates to
     * {@code implCloseChannel()}, which is where the failure is injected.
     */
    private static final class FailingCloseSocketChannel extends SocketChannel {
        FailingCloseSocketChannel() {
            super(java.nio.channels.spi.SelectorProvider.provider());
        }
        @Override public SocketChannel bind(SocketAddress sa) { throw new UnsupportedOperationException(); }
        @Override public <T> SocketChannel setOption(java.net.SocketOption<T> opt, T val) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> T getOption(java.net.SocketOption<T> opt) { throw new UnsupportedOperationException(); }
        @Override public java.util.Set<java.net.SocketOption<?>> supportedOptions() {
            throw new UnsupportedOperationException();
        }
        @Override public SocketChannel shutdownInput() { throw new UnsupportedOperationException(); }
        @Override public SocketChannel shutdownOutput() { throw new UnsupportedOperationException(); }
        @Override public java.net.Socket socket() { throw new UnsupportedOperationException(); }
        @Override public boolean isConnected() { return true; }
        @Override public boolean isConnectionPending() { return false; }
        @Override public boolean connect(SocketAddress sa) { throw new UnsupportedOperationException(); }
        @Override public boolean finishConnect() { throw new UnsupportedOperationException(); }
        @Override public SocketAddress getRemoteAddress() { return null; }
        @Override public SocketAddress getLocalAddress() { return null; }
        @Override public int read(ByteBuffer dst) { throw new UnsupportedOperationException(); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) { throw new UnsupportedOperationException(); }
        @Override public int write(ByteBuffer src) { throw new UnsupportedOperationException(); }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) { throw new UnsupportedOperationException(); }
        /** The pin: the base-class {@code close()} delegates through
         *  the final {@code implCloseChannel()} to this hook. */
        @Override protected void implCloseSelectableChannel() throws IOException {
            throw new IOException("injected close failure");
        }
        @Override protected void implConfigureBlocking(boolean block) { }
    }
}
