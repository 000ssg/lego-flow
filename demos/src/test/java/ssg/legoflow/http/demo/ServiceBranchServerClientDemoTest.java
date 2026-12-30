package ssg.legoflow.http.demo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the service-branch HTTP demo and verifies the manager-driven
 * datapath end to end: a GET round trip, a POST body round trip, and
 * the 404 routing — all on the channel manager's selector / ring /
 * parked-reader machinery (the D-14 service branch of the HTTP module).
 *
 * @since 0.3.0
 */
@Timeout(180)
class ServiceBranchServerClientDemoTest {

    @Test
    void testGetRoundTrip() {
        // Given: the demo with a service server and a service client on one manager rig
        var demo = new ServiceBranchServerClientDemo();

        // When: the demo runs its exchanges
        var result = demo.run();

        // Then: the GET round trip returned the server's body
        assertThat(result.getOk()).isTrue();
        assertThat(result.getBody()).isEqualTo("Hello, service branch!");
    }

    @Test
    void testPostBodyRoundTrip() {
        var result = new ServiceBranchServerClientDemo().run();

        // The POST body arrived complete at the server and was echoed exactly
        assertThat(result.postEchoed()).isTrue();
        assertThat(result.echoedBody()).isEqualTo("service branch body");
    }

    @Test
    void testUnmatchedRouteIs404() {
        var result = new ServiceBranchServerClientDemo().run();

        assertThat(result.notFound()).isTrue();
        // All three exchanges were served and counted
        assertThat(result.requestCount()).isEqualTo(3);
    }
}
