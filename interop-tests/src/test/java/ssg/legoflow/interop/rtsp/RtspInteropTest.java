package ssg.legoflow.interop.rtsp;

import org.junit.jupiter.api.*;
import ssg.legoflow.media.rtsp.client.RtspClient;
import static org.assertj.core.api.Assertions.*;

/**
 * Interoperability test: Lego Flow RTSP client ↔ real RTSP server.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Disabled("Reference: bluenviron/mediamtx v1.22.1 — needs Docker compose + test enable")
@Tag("interop-rest-infra")
class RtspInteropTest {

    private final String host = System.getProperty("interop.rtsp.host", "localhost");
    private final int port = Integer.parseInt(System.getProperty("interop.rtsp.port", "554"));

    @Test
    void testDescribe() throws Exception {
        var client = new RtspClient("rtsp://" + host + ":" + port + "/test");
        var response = client.describe();
        assertThat(response).isNotNull();
        client.close();
    }
}