package ssg.legoflow.ssh.server.service;

import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.auth.AuthResult;
import ssg.legoflow.ssh.auth.PasswordAuth;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.connection.SessionChannel;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/**
 * End-to-end test of the SSH server service (DP/DF/service branch):
 * a {@link SshServerService} whose accept + per-connection channels are
 * driven by the production {@link SelectableChannelManager} selector,
 * serving a raw-socket {@link SshClient} over loopback TCP.
 *
 * <p>Mirror image of {@code SshClientServiceEndToEndTest}: the protocol
 * logic is the same {@code SshServer} code the socket branch uses — only
 * where the bytes come from differs.
 */
@Timeout(30)
class SshServerServiceTest {

    private static final String TEST_USER = "testuser";
    private static final String TEST_PASS = "testpass123";

    private SelectableChannelManager manager;
    private ServiceContext context;
    private SshServerService service;

    private AuthContext authContext() {
        var authCtx = new AuthContext();
        authCtx.setPasswordValidator((user, pass) ->
                TEST_USER.equals(user) && TEST_PASS.equals(pass));
        return authCtx;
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
        if (service != null && service.isConnected()) {
            try { service.disconnect(context); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
        }
    }

    @Test
    void testBuilderValidation() {
        assertThatThrownBy(() ->
                SshServerService.builder("localhost", 0).authenticator(authContext()).build())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() ->
                SshServerService.builder("localhost", 0).hostKey(SshKeyPair.generate(new Ed25519())).build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testServerServiceBranchAcceptsAndServes() throws Exception {
        service = SshServerService.builder("localhost", 0)
                .hostKey(SshKeyPair.generate(new Ed25519()))
                .authenticator(authContext())
                .commandFactory((command, stdout, stderr) -> {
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
                })
                .name("ssh-server-e2e")
                .build();

        service.connect(context);
        int port = service.port();
        assertThat(port).isGreaterThan(0);
        assertThat(service.getServer().isRunning()).isTrue();

        try (var client = new SshClient()) {
            client.connect("localhost", port);
            AuthResult auth = client.authenticate(TEST_USER, new PasswordAuth(TEST_PASS));
            assertThat(auth).isInstanceOf(AuthResult.Success.class);

            SessionChannel session = client.openSession();
            session.requestExec("echo server-service-branch");
            byte[] data = session.receiveData(5000);
            assertThat(new String(data, StandardCharsets.UTF_8)).contains("server-service-branch");
        }

        service.disconnect(context);
        assertThat(service.getServer().isRunning()).isFalse();
    }
}
