package ssg.legoflow.http.proxy.demo;

import ssg.legoflow.http.core.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the REAL forward-proxy chain the demo builds: lego client →
 * ForwardProxyServer → lego HttpServerHost origin. No example.com, no
 * canned responses — every assertion is a loopback exchange.
 */
class ForwardProxyDemoTest {

    private SimpleForwardProxyDemo demo;

    @BeforeEach
    void setUp() throws IOException {
        demo = new SimpleForwardProxyDemo();
    }

    @AfterEach
    void tearDown() {
        demo.close();
    }

    @Test
    void testDemoRunsFullChain() throws Exception {
        // Given the real chain (client → proxy server → origin)
        // When the demo runs GET + POST + blocked host
        String result = demo.run();
        // Then the origin answered the GET, echoed the POST body, and
        // access control rejected the blocked host before the origin
        assertThat(result).contains("GET /page -> 200");
        assertThat(result).contains("origin-response /page");
        assertThat(result).contains("POST /echo -> 200");
        assertThat(result).contains("body=echo-me");
        assertThat(result).contains("GET blocked.com -> 403");
    }

    @Test
    void testGetThroughRealChain() throws IOException {
        // When a request rides the chain to a fresh path
        var response = demo.sendToOrigin("http://127.0.0.1:" + demo.getOriginPort() + "/fresh");
        // Then the origin answered with the path in the body
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBodyAsString()).isEqualTo("origin-response /fresh");
    }

    @Test
    void testBlockedHostRejectedByChain() throws IOException {
        // When the absolute URI names a host outside the allow list
        var response = demo.sendToOrigin("http://blocked.com/secret");
        // Then access control answers 403 without touching the origin
        assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void testRequestCountIncrements() throws Exception {
        demo.run();
        assertThat(demo.getProxy().getRequestCount()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void testProxyName() {
        assertThat(demo.getProxy().getConfig().getProxyName()).isEqualTo("demo-forward-proxy");
    }
}
