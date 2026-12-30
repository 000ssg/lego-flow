package ssg.legoflow.http.proxy.demo;

import ssg.legoflow.http.core.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the REAL reverse-proxy chain the demo builds: lego client →
 * lego HttpServerHost running the ProxyHandler → two lego HttpServerHost
 * backends. Every assertion is a loopback exchange.
 */
class ReverseProxyDemoTest {

    private ReverseProxyDemo demo;

    @BeforeEach
    void setUp() throws Exception {
        demo = new ReverseProxyDemo();
    }

    @AfterEach
    void tearDown() {
        demo.close();
    }

    @Test
    void testDemoRunsFullChain() throws Exception {
        // Given the real chain (client → proxy edge → two backends)
        // When the demo runs round-robin + POST + the health gate
        String result = demo.run();
        // Then both backends answered, the POST body round-tripped, and
        // the all-unhealthy gate produced a 503
        assertThat(result).contains("GET / -> 200");
        assertThat(result).contains("backend-1");
        assertThat(result).contains("backend-2");
        assertThat(result).contains("POST /echo -> 200");
        assertThat(result).satisfiesAnyOf(
                r -> assertThat(r).contains("backend-1-echo hello-backends"),
                r -> assertThat(r).contains("backend-2-echo hello-backends"));
        assertThat(result).contains("GET / (all unhealthy) -> 503");
    }

    @Test
    void testRoundRobinHitsBothBackends() throws Exception {
        // When four requests ride the catch-all route
        var seen = new java.util.HashSet<String>();
        for (int i = 0; i < 4; i++) {
            var response = demo.send("/");
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            seen.add(response.getBodyAsString());
        }
        // Then both backends were served (round-robin across the route)
        assertThat(seen).anySatisfy(body -> assertThat(body).startsWith("backend-1"));
        assertThat(seen).anySatisfy(body -> assertThat(body).startsWith("backend-2"));
    }

    @Test
    void testProxyName() {
        assertThat(demo.getProxy().getConfig().getProxyName()).isEqualTo("demo-reverse-proxy");
    }

    @Test
    void testSingleCatchAllRoute() {
        assertThat(demo.getProxy().getRoutes()).hasSize(1);
    }

    @Test
    void testRequestCountIncrements() throws Exception {
        demo.run();
        // 4 round-robin + 1 POST + 1 health-gated
        assertThat(demo.getProxy().getRequestCount()).isGreaterThanOrEqualTo(6);
    }
}
