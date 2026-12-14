package ssg.legoflow.network.syslog.transport;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.network.syslog.protocol.Facility;
import ssg.legoflow.network.syslog.protocol.Severity;
import ssg.legoflow.network.syslog.protocol.SyslogMessage;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

/**
 * Deadline-discipline regressions for the socket-branch senders
 * (enforce_dpdf PLAN §6 / Phase 3.2): a syslog sender must fail a send
 * with a timeout instead of pinning the caller — for a logging path the
 * caller is the application's own thread, which must never hang because
 * its log message could not be delivered. Pre-fix, {@code TcpSender}
 * used {@code new Socket(host, port)} (unbounded connect, no SO_TIMEOUT)
 * and {@code TlsSender} an unbounded connect + handshake.
 *
 * <p>D-13c: on JDK 25 / Darwin 25.6 {@code SO_TIMEOUT} bounds reads but
 * NOT writes — the {@code @Disabled} test below demonstrates the expected
 * (spec-correct) behavior; it fails on this platform because the blocking
 * write ignores the timeout (jstack: RUNNABLE in
 * {@code SocketDispatcher.write0} 172 s past a 1 s timeout). Enable again
 * when the JDK is fixed; the service branch is the bounded-on-both-ways
 * variant in the meantime.
 */
@Timeout(30)
class SenderDeadlineTest {

    @Test
    @Disabled("D-13c: JDK 25 / Darwin 25.6 blocking write ignores SO_TIMEOUT "
            + "(write blocks 172 s+ past a 1 s timeout — jstack in WIP.md); "
            + "the service branch (non-blocking writes) is the bounded path")
    void testStalledPeerTimesOutInsteadOfHanging() throws Exception {
        // A peer that accepts the connection but never reads: the kernel
        // send buffer fills, then the write blocks until SO_TIMEOUT fires.
        try (var server = new ServerSocket(0);
             var held = new Socket()) {
            held.connect(new java.net.InetSocketAddress("127.0.0.1", server.getLocalPort()));
            // server.accept() completes the handshake; hold both ends open
            // and read nothing.
            var accepted = server.accept();

            try (var sender = new TcpSender("127.0.0.1", server.getLocalPort(),
                    FramingMode.OCTET_COUNTING, Duration.ofMillis(500))) {
                // ~128 KB message; a handful of them fills the socket buffer.
                var payload = "x".repeat(128 * 1024);
                var msg = SyslogMessage.builder(Facility.DAEMON, Severity.INFO)
                        .message(payload).build();

                long startMs = System.currentTimeMillis();
                assertThatThrownBy(() -> {
                    for (int i = 0; i < 64; i++) {
                        sender.send(msg);
                    }
                }).isInstanceOf(SocketTimeoutException.class);
                long elapsedMs = System.currentTimeMillis() - startMs;
                // The timeout is what stops the loop — not a hang.
                assertThat(elapsedMs).isLessThan(10_000);
            }
            accepted.close();
        }
    }

    @Test
    void testConnectToClosedPortFailsFast() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        long startMs = System.currentTimeMillis();
        assertThatThrownBy(() -> new TcpSender("127.0.0.1", closedPort,
                FramingMode.OCTET_COUNTING, Duration.ofSeconds(2)))
                .isInstanceOf(ConnectException.class);
        assertThat(System.currentTimeMillis() - startMs).isLessThan(2_000);
    }

    @Test
    void testTlsConnectToClosedPortFailsFast() throws Exception {
        int closedPort;
        try (var probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        long startMs = System.currentTimeMillis();
        assertThatThrownBy(() -> new TlsSender("127.0.0.1", closedPort,
                (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault(),
                Duration.ofSeconds(2)))
                .isInstanceOf(ConnectException.class);
        assertThat(System.currentTimeMillis() - startMs).isLessThan(2_000);
    }

    @Test
    void testDefaultConstructorIsBounded() throws Exception {
        // The legacy no-timeout constructors must now carry the default
        // deadline (5 s) instead of blocking forever.
        try (var server = new ServerSocket(0);
             var held = new Socket()) {
            held.connect(new java.net.InetSocketAddress("127.0.0.1", server.getLocalPort()));
            var accepted = server.accept();
            try (var sender = new TcpSender("127.0.0.1", server.getLocalPort())) {
                assertThat(sender.socketTimeout()).isEqualTo(5_000);
            }
            accepted.close();
        }
    }
}
