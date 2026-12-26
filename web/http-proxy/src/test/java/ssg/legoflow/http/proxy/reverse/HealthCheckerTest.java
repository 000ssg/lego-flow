package ssg.legoflow.http.proxy.reverse;

import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.http.core.HttpStatus;
import ssg.legoflow.http.server.HttpServerHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
class HealthCheckerTest {

    private HealthChecker checker;

    @BeforeEach
    void setUp() {
        checker = new HealthChecker(Duration.ofMillis(100), Duration.ofSeconds(1), 3, 2);
    }

    @AfterEach
    void tearDown() {
        checker.close();
    }

    @Test
    void testAddAndRemoveBackend() {
        var backend = new BackendServer("b1", 8080);
        checker.addBackend(backend);
        assertThat(checker.getBackends()).hasSize(1);
        checker.removeBackend(backend);
        assertThat(checker.getBackends()).isEmpty();
    }

    @Test
    void testRunChecksMarksHealthy() {
        var backend = new BackendServer("b1", 8080);
        checker.addBackend(backend);
        checker.setHealthCheckFunction(_ -> true);
        checker.runChecks();
        assertThat(backend.isHealthy()).isTrue();
        assertThat(checker.getCheckCount()).isEqualTo(1);
    }

    @Test
    void testRunChecksMarksUnhealthy() {
        var backend = new BackendServer("b1", 8080);
        checker.addBackend(backend);
        checker.setHealthCheckFunction(_ -> false);
        checker.runChecks();
        assertThat(backend.isHealthy()).isFalse();
    }

    @Test
    void testRunChecksHandlesException() {
        var backend = new BackendServer("b1", 8080);
        checker.addBackend(backend);
        checker.setHealthCheckFunction(_ -> { throw new RuntimeException("fail"); });
        checker.runChecks();
        assertThat(backend.isHealthy()).isFalse();
    }

    @Test
    void testStartAndStop() throws InterruptedException {
        var backend = new BackendServer("b1", 8080);
        checker.addBackend(backend);
        checker.setHealthCheckFunction(_ -> true);

        checker.start();
        assertThat(checker.isRunning()).isTrue();
        Thread.sleep(300);
        assertThat(checker.getCheckCount()).isGreaterThan(0);

        checker.stop();
        assertThat(checker.isRunning()).isFalse();
    }

    @Test
    void testDoubleStartIgnored() {
        checker.start();
        checker.start(); // should not throw
        assertThat(checker.isRunning()).isTrue();
        checker.stop();
    }

    @Test
    void testDoubleStopIgnored() {
        checker.start();
        checker.stop();
        checker.stop(); // should not throw
        assertThat(checker.isRunning()).isFalse();
    }

    @Test
    void testCheckInterval() {
        assertThat(checker.getCheckInterval()).isEqualTo(Duration.ofMillis(100));
    }

    @Test
    void testThresholds() {
        assertThat(checker.getUnhealthyThreshold()).isEqualTo(3);
        assertThat(checker.getHealthyThreshold()).isEqualTo(2);
    }

    /**
     * The DEFAULT probe is a real HTTP GET over the lego-flow HttpClient —
     * pinned against a live lego responder (healthy) and a dead port
     * (unhealthy). The old fake default (always healthy) is gone: a test
     * must never pin a stub's output as if it were the real probe.
     */
    @Test
    void testDefaultProbeIsRealHttpGet() throws Exception {
        var dead = new BackendServer("127.0.0.1", 1); // port 1: nothing listens — refused fast
        assertThat(HealthChecker.probeBackend(dead, Duration.ofSeconds(5))).isFalse();

        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "healthy"));
        host.start();
        try {
            var live = new BackendServer("127.0.0.1", host.getPort());
            assertThat(HealthChecker.probeBackend(live, Duration.ofSeconds(5))).isTrue();
        } finally {
            host.close();
        }
    }

    @Test
    void testMultipleBackends() {
        var b1 = new BackendServer("b1", 8081);
        var b2 = new BackendServer("b2", 8082);
        checker.addBackend(b1);
        checker.addBackend(b2);
        checker.setHealthCheckFunction(backend -> backend.getHost().equals("b1"));
        checker.runChecks();
        assertThat(b1.isHealthy()).isTrue();
        assertThat(b2.isHealthy()).isFalse();
    }

    @Test
    void testCloseStopsChecker() {
        checker.start();
        checker.close();
        assertThat(checker.isRunning()).isFalse();
    }
}
