package ssg.legoflow.ssh.service;

import ssg.legoflow.ssh.auth.AuthContext;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.server.SshServer;
import ssg.legoflow.ssh.transport.SshTransportCodec;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * End-to-end test of the legacy {@link SshService} (DP/DF/service branch):
 * a service whose non-blocking channel is driven by the production
 * {@link SelectableChannelManager} selector, exchanging real SSH over
 * loopback TCP with an in-process {@link SshServer} (socket branch).
 *
 * <p>The existing {@link SshServiceTest} covers only pre-connect state
 * (builder, handlers, error arms); this is the first test that drives the
 * full service-branch lifecycle: connect (version exchange, key exchange,
 * password authentication), a raw-payload channel open + exec round trip
 * through the pipeline ring, and disconnect. Inbound is pumped through
 * {@code consume()} (one blocking {@code readPacket()} per call, the
 * 10 s stream-adapter budget; a timeout is stashed as the context
 * "ssh.error" attribute and the pump retries) and outbound through both
 * the {@code sendChannelData()} and {@code submit()} legs.
 *
 * <p>Budgets ride the D-38 30 s policy scale: the connect latch is the
 * production 5 s, the exec-output pump runs a 30 s deadline, and the
 * class backstop (90 s) outlasts one whole-JVM stall regime.
 */
@Timeout(90)
class SshServiceEndToEndTest {

    private static final String TEST_USER = "testuser";
    private static final String TEST_PASS = "testpass123";
    private static final String MARKER = "deterministic-legacy-ssh";

    private static SshServer server;
    private static int port;

    private SelectableChannelManager manager;
    private ServiceContext context;
    private SshService service;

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
        if (service != null && service.isConnected()) {
            try { service.disconnect(context); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
        }
    }

    @Test
    void testServiceBranchConnectsAuthenticatesAndExecs() throws Exception {
        service = SshService.builder("localhost", port)
                .username(TEST_USER).password(TEST_PASS).name("ssh-legacy-e2e").build();

        var ready = new CountDownLatch(1);
        service.onSessionReady(s -> ready.countDown());
        var output = new StringBuilder();
        var dataReady = new CountDownLatch(1);
        service.setChannelDataHandler(buf -> {
            if ((buf.get(0) & 0xFF) != 94) return; // SSH_MSG_CHANNEL_DATA
            var pb = buf.duplicate();
            pb.position(1); // skip the 1-byte message type, then
            pb.getInt(); // recipient channel
            byte[] data = SshTransportCodec.readBinary(pb); // length-prefixed data
            output.append(new String(data, StandardCharsets.UTF_8));
            if (output.toString().contains(MARKER)) {
                dataReady.countDown();
            }
        });

        // connect() blocks through the full handshake: version exchange,
        // KEXINIT + key exchange, password authentication, ssh-connection
        // service accept. The session-ready callback fires at the end of
        // authenticate(), before connect() returns.
        service.connect(context);
        assertThat(service.isConnected()).isTrue();
        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(service.getPipeline()).isNotNull();

        // Raw SSH_MSG_CHANNEL_OPEN (type "session"), local channel 0.
        ByteBuffer open = ByteBuffer.allocate(64);
        open.put((byte) 90);
        SshTransportCodec.writeString(open, "session");
        open.putInt(0);              // sender channel
        open.putInt(2 * 1024 * 1024); // initial window
        open.putInt(32 * 1024);      // max packet
        open.flip();
        byte[] openPayload = new byte[open.remaining()];
        open.get(openPayload);
        service.sendChannelData(0, ByteBuffer.wrap(openPayload));

        // Raw SSH_MSG_CHANNEL_REQUEST (exec, want-reply), recipient channel 0
        // (the server's findByRemoteId matches the client-assigned id). Sent
        // through the submit() leg to cover the outbound DP path as well.
        ByteBuffer req = ByteBuffer.allocate(128);
        req.put((byte) 98);
        req.putInt(0);
        SshTransportCodec.writeString(req, "exec");
        req.put((byte) 1);
        SshTransportCodec.writeString(req, "echo " + MARKER);
        req.flip();
        byte[] reqPayload = new byte[req.remaining()];
        req.get(reqPayload);
        service.submit(context, ByteBuffer.wrap(reqPayload));

        // Pump inbound through the pipeline ring: each consume() drains one
        // readPacket() (10 s stream budget while open). A timeout throws
        // inside processInboundData, is stashed as the context "ssh.error"
        // attribute, and the loop retries — a stalled read never loses data
        // already in the ring. Each cycle drains every buffered packet
        // (peek() > 0) so the response burst is consumed in one pass; the
        // 30 s deadline (D-38 scale) only bounds the idle wait between
        // latches.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!dataReady.await(250, TimeUnit.MILLISECONDS)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("exec output did not arrive within 30 s; ssh.error="
                        + context.getAttribute("ssh.error") + ", partial=" + output);
            }
            while (service.getPipeline().peek() > 0) {
                service.consume(context, ByteBuffer.wrap(new byte[1]));
            }
        }
        assertThat(output.toString()).contains(MARKER);

        service.disconnect(context);
        assertThat(service.isConnected()).isFalse();
    }

    @Test
    void testPreConnectBranches() {
        service = SshService.builder("localhost", port).name("ssh-legacy-pre").build();

        assertThat(service.getPipeline()).isNull();
        assertThat(service.getTransport()).isNull();

        // consume/submit before connect: the inbound/outbound processors
        // early-return on the null transport (no packet read is attempted)
        assertThatCode(() -> service.consume(context, ByteBuffer.wrap(new byte[1])))
                .doesNotThrowAnyException();
        assertThatCode(() -> service.submit(context, ByteBuffer.wrap(new byte[1])))
                .doesNotThrowAnyException();

        // sendChannelData before connect: the ensureConnected guard
        assertThatThrownBy(() -> service.sendChannelData(0, ByteBuffer.wrap(new byte[1])))
                .isInstanceOf(java.io.IOException.class);

        // handler arms: onRead before the pipeline exists falls back to the
        // direct consume arm; onWrite before init and sendData while
        // disconnected are no-ops
        var handler = (SshChannelHandler) service.createChannelHandler();
        assertThatCode(() -> handler.onRead(null, ByteBuffer.wrap(new byte[1])))
                .doesNotThrowAnyException();
        assertThatCode(() -> handler.onWrite(null)).doesNotThrowAnyException();
        assertThatCode(() -> handler.sendData(null, ByteBuffer.wrap(new byte[1])))
                .doesNotThrowAnyException();
    }
}
