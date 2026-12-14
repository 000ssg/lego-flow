package ssg.legoflow.network.syslog.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.network.syslog.protocol.Facility;
import ssg.legoflow.network.syslog.protocol.Severity;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import ssg.legoflow.network.syslog.transport.TlsCollector;
import ssg.legoflow.network.syslog.transport.TlsSender;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import javax.net.ssl.SSLContext;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Cross-branch E2E for the shared TLS data filter (enforce_dpdf 3.7 /
 * R-4): the service branch's {@code SslByteFilter}-backed pipeline
 * speaking TLS to the socket branch's {@code SSLSocket} implementations,
 * and vice versa. Proves the filter and the socket branch are
 * wire-compatible — the same self-signed key pair on both sides.
 *
 * <p>Lifecycle mirrors {@code SyslogCollectorServiceTest}: one
 * manager-driven service per test, socket-branch peer on loopback.
 *
 * <p>The receive latches run a 30 s load-tolerant budget: a healthy
 * loopback TLS handshake + framed message is sub-second, but whole-JVM
 * stalls under the full-graph parallel CI load have exceeded 5 s
 * (observed: testServiceSenderAgainstSocketTlsCollector failing on the
 * 5 s budget in run 129734488109). The connect path carries the same
 * D-31/D-33 load-tolerance budgets (30 s handshake wait, 30 s
 * flush-before-close), and the class backstop @Timeout(120) must let a
 * test that legitimately burns every budget (5 s TCP connect + 30 s
 * handshake + 30 s latch + 30 s teardown flush = 95 s) finish with the
 * real failure instead of being cut off (D-36 backstop rule).
 */
@Timeout(120)
class SyslogTlsServiceTest {

    private static SSLContext clientCtx;
    private static SSLContext serverCtx;

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;

    @BeforeAll
    static void buildContexts() {
        clientCtx = TestSsl.context();
        serverCtx = TestSsl.context();
    }

    @BeforeEach
    void startRig() {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    private SyslogMessage message(String text) {
        return SyslogMessage.builder(Facility.DAEMON, Severity.INFO)
                .hostname("svchost")
                .message(text)
                .build();
    }

    /**
     * Service-branch sender (TLS DF) → socket-branch TlsCollector
     * (SSLSocket). The client hello leaves through the send gate's
     * pre-handshake path, the handshake completes on the wire, then the
     * framed message arrives decrypted.
     */
    @Test
    void testServiceSenderAgainstSocketTlsCollector() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var socketCollector = new TlsCollector(0, serverCtx.getServerSocketFactory());
        socketCollector.start(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            var sender = SyslogSenderService.builder("127.0.0.1", socketCollector.localPort())
                    .ssl(clientCtx)
                    .build();
            sender.connect(ctx);
            try {
                sender.send(message("service tls sender"));
            } finally {
                sender.disconnect(ctx);
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("service tls sender");
        } finally {
            socketCollector.close();
            manager.stopEventLoop();
            manager.close();
        }
    }

    /**
     * Socket-branch TlsSender (SSLSocket) → service-branch collector
     * (TLS DF). Per-client filter on the manager-driven accept path:
     * the engine's handshake output is queued onto the client's
     * outbound path and drained by the selector, the plaintext ring
     * feeds the shared frame decoder.
     */
    @Test
    void testServiceCollectorAgainstSocketTlsSender() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var collector = SyslogCollectorService.builder(0)
                .ssl(serverCtx)
                .build();
        collector.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            collector.connect(ctx);
            try (var sender = new TlsSender("127.0.0.1", collector.localPort(),
                    clientCtx.getSocketFactory())) {
                sender.send(message("socket tls sender"));
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("socket tls sender");
        } finally {
            if (collector.isConnected()) collector.disconnect(ctx);
            manager.stopEventLoop();
            manager.close();
        }
    }

    /**
     * Fully DP/DF loop: service-branch TLS sender → service-branch TLS
     * collector. Both sides run the same shared filter — the end-to-end
     * form TLS takes in the unified architecture.
     */
    @Test
    void testServiceToServiceTlsLoop() throws Exception {
        var received = new CopyOnWriteArrayList<SyslogMessage>();
        var latch = new CountDownLatch(1);
        var collector = SyslogCollectorService.builder(0)
                .ssl(serverCtx)
                .build();
        collector.setHandler(msg -> {
            received.add(msg);
            latch.countDown();
        });
        try {
            collector.connect(ctx);
            var sender = SyslogSenderService.builder("127.0.0.1", collector.localPort())
                    .ssl(clientCtx)
                    .build();
            sender.connect(ctx);
            try {
                sender.send(message("dpdf tls loop"));
            } finally {
                sender.disconnect(ctx);
            }
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().message()).isEqualTo("dpdf tls loop");
        } finally {
            if (collector.isConnected()) collector.disconnect(ctx);
            manager.stopEventLoop();
            manager.close();
        }
    }
}
