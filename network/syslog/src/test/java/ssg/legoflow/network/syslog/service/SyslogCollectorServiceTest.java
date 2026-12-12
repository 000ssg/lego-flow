package ssg.legoflow.network.syslog.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import ssg.legoflow.network.syslog.protocol.Facility;
import ssg.legoflow.network.syslog.protocol.Severity;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.network.syslog.transport.FramingMode;
import ssg.legoflow.network.syslog.transport.SyslogFraming;
import ssg.legoflow.network.syslog.protocol.SyslogCodec;
import ssg.legoflow.network.syslog.transport.TcpSender;
import ssg.legoflow.network.syslog.transport.UdpSender;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for the syslog collector's DP/DF/service branch (enforce_dpdf
 * Phase 3.4): lifecycle, and L3/L4 loopback interop — socket-branch
 * senders against a service-branch collector (manager-driven accept
 * path, shared {@code SyslogFrameDecoder} core), the mirror of the
 * Phase 3.3 sender-branch tests.
 */
@Timeout(120)
class SyslogCollectorServiceTest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;

    @BeforeEach
    void startRig() {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    private void stopRig(SyslogCollectorService service) throws Exception {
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
        var service = SyslogCollectorService.builder(0).build();
        assertThat(service).isNotNull();
    }

    @Test void testInitialStateIsDisconnected() {
        var service = SyslogCollectorService.builder(0).build();
        assertThat(service.isConnected()).isFalse();
    }

    @Test void testDisconnectBeforeConnectDoesNotThrow() {
        var service = SyslogCollectorService.builder(0).build();
        try { service.disconnect(service.getServiceContext()); } catch (Exception e) { fail("should not throw"); }
    }

    @Test void testBuilderWithUdpMode() {
        var service = SyslogCollectorService.builder(0)
                .mode(SyslogCollectorService.TransportMode.UDP)
                .build();
        assertThat(service.getPriority()).isEqualTo(100); // default
    }

    @Test void testBuilderWithPriority() {
        var service = SyslogCollectorService.builder(0).priority(90).build();
        assertThat(service.getPriority()).isEqualTo(90);
    }

    @Test void testChannelHandlerCanBeCreated() {
        var service = SyslogCollectorService.builder(0).build();
        assertThat(service.createChannelHandler()).isNotNull();
    }

    // --- L3/L4 loopback interop: socket-branch senders against service collector ---

    @Test
    void testTcpSendReachesServiceBranchCollector() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var service = SyslogCollectorService.builder(0)
                .name("syslog-collector-test")
                .build();
        service.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            service.connect(ctx);
            assertThat(service.localPort()).isPositive();
            try (var sender = new TcpSender("127.0.0.1", service.localPort(), FramingMode.OCTET_COUNTING)) {
                sender.send(message("socket sender test"));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("socket sender test");
        } finally {
            stopRig(service);
        }
    }

    @Test
    void testNonTransparentFramingAutoDetected() throws Exception {
        // First byte is '<' (not a digit) — the shared decoder must
        // select non-transparent framing for this connection.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var service = SyslogCollectorService.builder(0).build();
        service.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            service.connect(ctx);
            try (var sender = new TcpSender("127.0.0.1", service.localPort(), FramingMode.NON_TRANSPARENT)) {
                sender.send(message("non-transparent"));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("non-transparent");
        } finally {
            stopRig(service);
        }
    }

    @Test
    void testMultipleClientsAreIsolated() throws Exception {
        // Per-client decoders: two senders, two connections, no frame
        // leakage between them.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(2);
        var service = SyslogCollectorService.builder(0).build();
        service.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            service.connect(ctx);
            int port = service.localPort();
            try (var s1 = new TcpSender("127.0.0.1", port);
                 var s2 = new TcpSender("127.0.0.1", port)) {
                s1.send(message("client one"));
                s2.send(message("client two"));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(2);
            var texts = received.stream().map(SyslogMessage::message).toList();
            assertThat(texts).containsExactlyInAnyOrder("client one", "client two");
        } finally {
            stopRig(service);
        }
    }

    @Test
    void testBadMessageDroppedWithoutKillingConnection() throws Exception {
        // A non-RFC5424 line in non-transparent framing: the message is
        // dropped, the connection survives, the next message lands.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var service = SyslogCollectorService.builder(0).build();
        service.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            service.connect(ctx);
            try (var socket = new Socket("127.0.0.1", service.localPort());
                 OutputStream out = socket.getOutputStream()) {
                out.write("garbage line\n".getBytes(StandardCharsets.UTF_8));
                out.write(SyslogFraming.frame(
                        SyslogCodec.encodeToBytes(message("after garbage")),
                        FramingMode.NON_TRANSPARENT));
                out.flush();
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("after garbage");
        } finally {
            stopRig(service);
        }
    }

    @Test
    void testUdpSendReachesServiceBranchCollector() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var service = SyslogCollectorService.builder(0)
                .mode(SyslogCollectorService.TransportMode.UDP)
                .name("syslog-collector-udp")
                .build();
        service.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            service.connect(ctx);
            try (var sender = new UdpSender("127.0.0.1", service.localPort())) {
                sender.send(message("service udp collector"));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("service udp collector");
        } finally {
            stopRig(service);
        }
    }

    @Test
    void testDpDfConsumeDecodesMessage() {
        // DP/DF path: an upstream filter hands an encoded message in.
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var service = SyslogCollectorService.builder(0).build();
        service.setHandler(received::add);
        service.consume(ctx, java.nio.ByteBuffer.wrap(
                SyslogCodec.encodeToBytes(message("dpdf path"))));
        assertThat(received).hasSize(1);
        assertThat(received.getFirst().message()).isEqualTo("dpdf path");
    }
}
