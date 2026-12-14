package ssg.legoflow.ftp.data;

import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bounded data-read contract (D-47, CI run 132357596061): the data socket
 * of both connection types must fail a silent/dead peer with
 * {@link SocketTimeoutException} at the cap — an unbounded read pinned the
 * FTP E2E client for 40 minutes when the service-branch server died
 * mid-transfer, and JUnit's same-thread {@code @Timeout} cannot interrupt
 * a thread in a native socket read. Tests use a short cap (200 ms); the
 * production default is 30 s (the D-38 scale).
 */
class DataConnectionReadTimeoutTest {

    private static final int SHORT_TIMEOUT_MS = 200;
    private static final long FAIL_FAST_CEILING_MS = 5_000;

    private final InetAddress loopback = InetAddress.getLoopbackAddress();

    /** Reads once from {@code is}; returns the thrown error (null = no error). */
    private static Throwable readOnce(java.io.InputStream is) {
        try {
            is.read();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    @Test
    void activeClientReadFailsBoundedOnSilentPeer() throws Exception {
        var conn = new ActiveDataConnection(loopback, 0, false, SHORT_TIMEOUT_MS);
        try {
            // stand-in for the FTP server: connect, then go silent
            var peer = new Socket();
            peer.connect(new InetSocketAddress(loopback, conn.localPort()), 2_000);
            conn.open(); // accept
            var is = conn.getInputStream();
            var t0 = System.nanoTime();
            var failure = readOnce(is);
            var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(failure).isInstanceOf(SocketTimeoutException.class);
            assertThat(elapsed).isLessThan(FAIL_FAST_CEILING_MS);
            peer.close();
        } finally {
            conn.close();
        }
    }

    @Test
    void activeClientReadReturnsFlowingDataBeforeFailingOnSilence() throws Exception {
        var conn = new ActiveDataConnection(loopback, 0, false, SHORT_TIMEOUT_MS);
        try {
            var peer = new Socket();
            peer.connect(new InetSocketAddress(loopback, conn.localPort()), 2_000);
            conn.open();
            var is = conn.getInputStream();
            // one byte arrives, then the peer goes silent: the byte is
            // delivered, the NEXT read fails at the cap
            peer.getOutputStream().write(0x42);
            peer.getOutputStream().flush();
            assertThat(is.read()).isEqualTo(0x42);
            var t0 = System.nanoTime();
            var failure = readOnce(is);
            var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(failure).isInstanceOf(SocketTimeoutException.class);
            // the cap really fired (not an immediate error), and it fired
            // within the fail-fast ceiling
            assertThat(elapsed).isGreaterThanOrEqualTo(SHORT_TIMEOUT_MS / 2);
            assertThat(elapsed).isLessThan(FAIL_FAST_CEILING_MS);
            peer.close();
        } finally {
            conn.close();
        }
    }

    @Test
    void activeServerReadFailsBoundedOnSilentPeer() throws Exception {
        try (var listener = new ServerSocket(0, 1, loopback)) {
            var conn = new ActiveDataConnection(loopback, listener.getLocalPort(), true, SHORT_TIMEOUT_MS);
            var accepted = new CountDownLatch(1);
            var hold = new CountDownLatch(1);
            var accepter = Thread.ofVirtual().start(() -> {
                try (var s = listener.accept()) {
                    accepted.countDown();
                    // hold the accepted socket open and silent until released
                    hold.await(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // listener closed by the test
                }
            });
            conn.open(); // server connects TO the client listener
            assertTrue(accepted.await(5, TimeUnit.SECONDS));
            var is = conn.getInputStream();
            var t0 = System.nanoTime();
            var failure = readOnce(is);
            var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(failure).isInstanceOf(SocketTimeoutException.class);
            assertThat(elapsed).isLessThan(FAIL_FAST_CEILING_MS);
            conn.close();
            hold.countDown();
            joinQuietly(accepter);
        }
    }

    @Test
    void passiveClientReadFailsBoundedOnSilentPeer() throws Exception {
        var serverConn = new PassiveDataConnection(loopback, 0, true);
        try {
            var conn = new PassiveDataConnection(loopback, serverConn.localPort(), false, SHORT_TIMEOUT_MS);
            conn.open(); // client connects to the server listener
            serverConn.open(); // server accepts; goes silent
            var is = conn.getInputStream();
            var t0 = System.nanoTime();
            var failure = readOnce(is);
            var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(failure).isInstanceOf(SocketTimeoutException.class);
            assertThat(elapsed).isLessThan(FAIL_FAST_CEILING_MS);
            conn.close();
        } finally {
            serverConn.close();
        }
    }

    @Test
    void passiveServerReadFailsBoundedOnSilentPeer() throws Exception {
        var serverConn = new PassiveDataConnection(loopback, 0, true, SHORT_TIMEOUT_MS);
        try {
            var clientConn = new PassiveDataConnection(loopback, serverConn.localPort(), false);
            clientConn.open();
            serverConn.open();
            var is = serverConn.getInputStream();
            var t0 = System.nanoTime();
            var failure = readOnce(is);
            var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(failure).isInstanceOf(SocketTimeoutException.class);
            assertThat(elapsed).isLessThan(FAIL_FAST_CEILING_MS);
            clientConn.close();
        } finally {
            serverConn.close();
        }
    }

    @Test
    void nonPositiveReadTimeoutIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new ActiveDataConnection(loopback, 0, false, 0));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new PassiveDataConnection(loopback, 0, true, -1));
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
