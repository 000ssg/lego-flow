package ssg.legoflow.interop.coap;

import org.junit.jupiter.api.*;
import ssg.legoflow.coap.client.CoapResponse;
import ssg.legoflow.coap.client.service.CoapClientService;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: Lego Flow CoAP client ↔ real CoAP server
 * (Eclipse Californium, see {@code docker-compose.rest-infra.yml}).
 *
 * <p>Uses the SERVICE-BRANCH client (the module default, D-30): it opens its
 * datagram channel <b>family-matched to the resolved target</b> (WIP D-13b —
 * a dual-stack wildcard socket carrying single-stack loopback traffic loses
 * response datagrams on JDK 25 / Darwin 25.6, which is why the old
 * socket-branch client never got a reply). The target host defaults to
 * {@code 127.0.0.1} (not {@code localhost}, which may resolve to {@code ::1}
 * first on a dual-stack host while the server/forwarder is IPv4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("interop-rest-infra")
class CoapInteropTest {

    private final String host = System.getProperty("interop.coap.host", "127.0.0.1");
    private final int port = Integer.parseInt(System.getProperty("interop.coap.port", "5683"));

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private CoapClientService client;

    @BeforeAll
    void setUp() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    @AfterAll
    void tearDown() {
        // Client before the rig: its disconnect unregisters the channel on
        // the still-running manager.
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    @Timeout(60)
    void testGet() throws Exception {
        client = CoapClientService.builder(host, port)
                .name("interop-coap-client")
                .build();
        client.connect(ctx);

        CoapResponse response = client.client().get("/test");
        assertThat(response).isNotNull();
        assertThat(response.isSuccess()).isTrue();
        assertThat(response.code()).isEqualTo(CoapCode.CONTENT);
        assertThat(response.getPayloadString()).isEqualTo("Lego Flow CoAP Interop");
    }
}
