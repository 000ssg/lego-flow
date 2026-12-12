package ssg.legoflow.network.syslog.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import ssg.legoflow.network.syslog.protocol.Facility;
import ssg.legoflow.network.syslog.protocol.Severity;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.network.syslog.transport.TcpCollector;
import ssg.legoflow.network.syslog.transport.UdpCollector;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the syslog sender's DP/DF/service branch (enforce_dpdf
 * Phase 3.3): lifecycle, and L3/L4 loopback interop — a service-branch
 * sender (manager-driven channels, production selector) against the
 * socket-branch collectors, which share the framing/codec core.
 */
@Timeout(120)
class SyslogSenderServiceTest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;

    @BeforeEach
    void startRig() {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    private void stopRig(SyslogSenderService service) throws Exception {
        if (service != null && service.isConnected()) {
            try { service.disconnect(ctx); } catch (Exception ignored) {}
        }
        manager.stopEventLoop();
        manager.close();
    }

    private SyslogMessage message(String text) {
        return SyslogMessage.builder(Facility.DAEMON, Severity.INFO)
                .hostname("svchost")
                .message(text)
                .build();
    }

    // --- lifecycle ---

    @Test void testBuilderCreatesService() {
        var service = SyslogSenderService.builder("syslog.local", 514).build();
        assertThat(service).isNotNull();
    }

    @Test void testInitialStateIsDisconnected() {
        var service = SyslogSenderService.builder("localhost", 514).build();
        assertThat(service.isConnected()).isFalse();
    }

    @Test void testDisconnectBeforeConnectDoesNotThrow() {
        var service = SyslogSenderService.builder("localhost", 514).build();
        try { service.disconnect(service.getServiceContext()); } catch (Exception e) { fail("should not throw"); }
    }

    @Test void testBuilderWithUdpMode() {
        var service = SyslogSenderService.builder("syslog.local", 514)
                .mode(SyslogSenderService.TransportMode.UDP)
                .build();
        assertThat(service.getPriority()).isEqualTo(100); // default
    }

    @Test void testBuilderWithPriority() {
        var service = SyslogSenderService.builder("syslog.local", 514).priority(90).build();
        assertThat(service.getPriority()).isEqualTo(90);
    }

    @Test void testChannelHandlerCanBeCreated() {
        var service = SyslogSenderService.builder("localhost", 514).build();
        var handler = service.createChannelHandler();
        assertThat(handler).isNotNull();
    }

    @Test void testPipelineIsNullBeforeConnect() {
        var service = SyslogSenderService.builder("localhost", 514).build();
        assertThat(service.getPipeline()).isNull();
    }

    @Test void testRecordTypesAreAccessible() {
        var result = SyslogSenderService.SyslogSendResult.ok("message sent");
        assertThat(result.success()).isTrue();
        assertThat(result.message()).isEqualTo("message sent");

        var error = SyslogSenderService.SyslogSendResult.error("connection failed");
        assertThat(error.success()).isFalse();
        assertThat(error.message()).isEqualTo("connection failed");
    }

    // --- L3/L4 loopback interop: service sender against socket-branch collectors ---

    @Test
    void testTcpSendReachesSocketBranchCollector() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        try (var collector = new TcpCollector(0)) {
            collector.start(msg -> {
                received.add(msg);
                latch.countDown();
            });
            var service = SyslogSenderService.builder("127.0.0.1", collector.localPort())
                    .name("syslog-sender-test")
                    .build();
            try {
                service.connect(ctx);
                service.send(message("service tcp test"));
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(received).hasSize(1);
                assertThat(received.getFirst().message()).isEqualTo("service tcp test");
            } finally {
                stopRig(service);
            }
        }
    }

    @Test
    void testOneShotCloseAfterSendStillDelivers() throws Exception {
        // D-12 regression at the module level: send() is enqueue-only;
        // disconnect must flush the queue before closing or the message
        // is discarded before the wire.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        try (var collector = new TcpCollector(0)) {
            collector.start(msg -> {
                received.add(msg);
                latch.countDown();
            });
            var service = SyslogSenderService.builder("127.0.0.1", collector.localPort())
                    .name("syslog-sender-oneshot")
                    .build();
            try {
                service.connect(ctx);
                service.send(message("one-shot message"));
                service.disconnect(ctx); // closes the connection right away
            } finally {
                manager.stopEventLoop();
                manager.close();
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("one-shot message");
        }
    }

    @Test
    void testUdpSendReachesSocketBranchCollector() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        try (var collector = new UdpCollector(0)) {
            collector.start(msg -> {
                received.add(msg);
                latch.countDown();
            });
            var service = SyslogSenderService.builder("127.0.0.1", collector.localPort())
                    .mode(SyslogSenderService.TransportMode.UDP)
                    .name("syslog-sender-udp")
                    .build();
            try {
                service.connect(ctx);
                service.send(message("service udp test"));
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(received).hasSize(1);
                assertThat(received.getFirst().message()).isEqualTo("service udp test");
            } finally {
                stopRig(service);
            }
        }
    }

    @Test
    void testConnectToClosedPortFailsBounded() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        var service = SyslogSenderService.builder("127.0.0.1", closedPort)
                .name("syslog-sender-refused")
                .build();
        long startMs = System.currentTimeMillis();
        assertThatThrownBy(() -> service.connect(ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("127.0.0.1");
        assertThat(System.currentTimeMillis() - startMs).isLessThan(10_000);
        stopRig(service);
    }

    @Test
    void testDpDfConsumeSendsEncodedBytes() throws Exception {
        // The DP/DF path: an upstream filter hands pre-encoded message
        // bytes to the service; the service frames + sends them.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        try (var collector = new TcpCollector(0)) {
            collector.start(msg -> {
                received.add(msg);
                latch.countDown();
            });
            var service = SyslogSenderService.builder("127.0.0.1", collector.localPort())
                    .name("syslog-sender-dpdf")
                    .build();
            try {
                service.connect(ctx);
                var encoded = ssg.legoflow.network.syslog.protocol.SyslogCodec
                        .encodeToBytes(message("dpdf path"));
                service.consume(ctx, java.nio.ByteBuffer.wrap(encoded));
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(received).hasSize(1);
                assertThat(received.getFirst().message()).isEqualTo("dpdf path");
            } finally {
                stopRig(service);
            }
        }
    }
}
