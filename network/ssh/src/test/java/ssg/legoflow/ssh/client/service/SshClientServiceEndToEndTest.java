package ssg.legoflow.ssh.client.service;

import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/**
 * End-to-end test of the SSH client service (DP/DF/service branch):
 * a {@link SshClientService} whose channel is driven by the production
 * {@link SelectableChannelManager} selector, exchanging real SSH over
 * loopback TCP with an in-process {@link SshServer} (socket branch).
 *
 * <p>Proves the service branch runs the identical protocol path:
 * connect, key exchange, password authentication, and exec output.
 */
@Timeout(30)
class SshClientServiceEndToEndTest {

    private static final String TEST_USER = "testuser";
    private static final String TEST_PASS = "testpass123";

    private static SshServer server;
    private static int port;

    private SelectableChannelManager manager;
    private ServiceContext context;
    private SshClientService service;

    @BeforeAll
    static void startServer() throws Exception {
        server = new SshServer();
        server.setHostKey(SshKeyPair.generate(new Ed25519()));

        var authCtx = new AuthContext();
        authCtx.setPasswordValidator((user, pass) ->
                TEST_USER.equals(user) && TEST_PASS.equals(pass));
        server.setAuthenticator(authCtx);

        server.setCommandFactory((command, stdout, stderr) -> {
            try {
                if (command.startsWith("echo ")) {
                    String msg = command.substring(5).trim();
                    stdout.write((msg + "\n").getBytes(StandardCharsets.UTF_8));
                    return 0;
                }
            } catch (java.io.IOException e) {
                return 1;
            }
            return 1;
        });

        server.bind(0);
        port = server.port();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void setUpManager() {
        context = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(context, 65536, 50);
        context.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    @AfterEach
    void tearDownManager() {
        if (manager != null) {
            manager.stopEventLoop();
        }
        if (service != null && service.isConnected()) {
            try { service.disconnect(context); } catch (Exception ignored) {}
        }
    }

    @Test
    void testServiceBranchConnectsAuthenticatesAndExecs() throws Exception {
        service = SshClientService.builder("localhost", port).name("ssh-e2e").build();

        service.connect(context);
        assertThat(service.isConnected()).isTrue();

        var client = service.getClient();
        assertThat(client).isNotNull();

        AuthResult auth = client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS));
        assertThat(auth).isInstanceOf(AuthResult.Success.class);

        SessionChannel session = client.openSession();
        session.requestExec("echo dpdf-service-branch");
        byte[] data = session.receiveData(5000);
        assertThat(new String(data, StandardCharsets.UTF_8)).contains("dpdf-service-branch");

        service.disconnect(context);
        assertThat(service.isConnected()).isFalse();
    }

    @Test
    void testServiceBranchPipelineExposed() {
        service = SshClientService.builder("localhost", port).name("ssh-e2e").build();
        assertThat(service.getPipeline()).isNull();
        service.connect(context);
        assertThat(service.getPipeline()).isNotNull();
    }
}
