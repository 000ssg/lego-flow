package ssg.legoflow.ftp.service;

import ssg.legoflow.ftp.client.FtpClient;
import ssg.legoflow.ftp.client.FtpClientConfig;
import ssg.legoflow.ftp.client.FtpFileEntry;
import ssg.legoflow.ftp.client.service.FtpClientService;
import ssg.legoflow.ftp.server.FtpServer;
import ssg.legoflow.ftp.server.FtpServerConfig;
import ssg.legoflow.ftp.server.FtpServerService;
import ssg.legoflow.ftp.server.InMemoryFileSystem;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-branch E2E for the FTP service branch (enforce_dpdf Phase 4.7):
 * the dual-channel mapping (control = primary slot, data = auxiliary
 * channels) is exercised across both directions of the branch boundary —
 * service client ↔ socket server, socket client ↔ service server — and
 * service ↔ service, in BOTH passive and active modes. Proves the
 * branches are wire-compatible on the same RFC 959 core.
 *
 * <p>Lifecycle mirrors the syslog service-branch tests: one
 * manager-driven service per test, loopback only.
 */
/**
 * Class backstop 300 s (was 90 s, D-31/D-33 load-tolerance policy, CI run
 * 130688521811): the per-exchange budgets are hang detectors sized to
 * outlast the full-graph CI stall regime (control connect 30 s, data
 * connect 60 s, data read 30 s) — a test whose every budget legitimately
 * burns under starvation must still finish with the IOException, not be
 * cut off mid-flight by the class timeout; 300 s keeps a hard bound on a
 * genuinely hung lifecycle (the same scale as the sibling eval/E2E
 * classes).
 *
 * <p>CLIENT control-read budget 90 s (was the 30 s default, D-31/D-33
 * policy, CI run 130804720092): in ACTIVE mode the service server's
 * per-exchange work runs under the 60 s data-connect latch, so the
 * client's hang detector must OUTLAST the server's legitimate
 * worst-case or a stall makes the client fail with a bare read timeout
 * while the server would still have answered (both active-mode tests
 * failed exactly that way). 90 s = 60 s server worst-case + 30 s
 * margin; {@link #e2eClientConfig()} applies it to every client in the
 * matrix.
 */
@Timeout(300)
class FtpServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;

    @BeforeEach
    void startRig() {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();
    }

    @AfterEach
    void stopRig() {
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    /**
     * Load-tolerant control-read budget for the E2E clients (D-31/D-33
     * policy, CI run 130804720092): the DEFAULT 30 s soTimeout is a HANG
     * DETECTOR that must outlast the service SERVER's legitimate
     * per-exchange work — in active mode the server's data-connect latch
     * alone is 60 s (D-36), so a 30 s client detector loses to it under
     * a stall and fails the test with a bare read timeout while the
     * server would still have answered. 90 s = the 60 s server
     * worst-case + 30 s margin; the 300 s class backstop still bounds a
     * genuinely hung exchange.
     */
    private static FtpClientConfig e2eClientConfig() {
        return FtpClientConfig.builder().soTimeout(Duration.ofSeconds(90)).build();
    }

    /** A deterministic patterned payload large enough to cross buffer boundaries. */
    private static byte[] payload(int seed, int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        return data;
    }

    private static InMemoryFileSystem seededFs() throws IOException {
        var fs = new InMemoryFileSystem();
        try (var os = fs.writeFile("/seed.txt")) {
            os.write("seed-data".getBytes(StandardCharsets.UTF_8));
        }
        return fs;
    }

    /** Runs the full command surface on an attached client core. */
    private static void exercise(FtpClient client) throws IOException {
        client.login("user", "pass");

        var entries = client.list("/");
        assertThat(entries).extracting(FtpFileEntry::name).contains("seed.txt");

        var data = payload(42, 256 * 1024);
        client.put(new ByteArrayInputStream(data), "/uploaded.bin");
        try (var is = client.get("/uploaded.bin")) {
            assertThat(is.readAllBytes()).isEqualTo(data);
        }

        assertThat(client.mlsd("/"))
                .extracting(FtpFileEntry::name)
                .contains("uploaded.bin", "seed.txt");

        client.delete("/uploaded.bin");
        assertThat(client.nlst("/")).doesNotContain("uploaded.bin");
    }

    // ---- service client ↔ socket server ----

    @Test
    void testServiceClientAgainstSocketServerPassive() throws Exception {
        var server = new FtpServer(FtpServerConfig.builder().host("127.0.0.1").port(0).build());
        server.setFileSystem(seededFs());
        server.start();
        try {
            var service = FtpClientService.builder("127.0.0.1", server.getPort())
                    .config(e2eClientConfig()).build();
            service.connect(ctx);
            try {
                exercise(service.getClient());
            } finally {
                service.disconnect(ctx);
            }
        } finally {
            server.close();
        }
    }

    @Test
    void testServiceClientAgainstSocketServerActive() throws Exception {
        var server = new FtpServer(FtpServerConfig.builder().host("127.0.0.1").port(0).build());
        server.setFileSystem(seededFs());
        server.start();
        try {
            var service = FtpClientService.builder("127.0.0.1", server.getPort())
                    .config(e2eClientConfig()).build();
            service.connect(ctx);
            try {
                var client = service.getClient();
                client.setPassiveMode(false);
                exercise(client);
            } finally {
                service.disconnect(ctx);
            }
        } finally {
            server.close();
        }
    }

    // ---- socket client ↔ service server ----

    @Test
    void testSocketClientAgainstServiceServerPassive() throws Exception {
        var service = FtpServerService.builder()
                .host("127.0.0.1").port(0).fileSystem(seededFs()).build();
        service.connect(ctx);
        try {
            var client = new FtpClient(e2eClientConfig());
            client.connect("127.0.0.1", service.localPort());
            try {
                exercise(client);
            } finally {
                client.disconnect();
            }
        } finally {
            service.disconnect(ctx);
        }
    }

    @Test
    void testSocketClientAgainstServiceServerActive() throws Exception {
        var service = FtpServerService.builder()
                .host("127.0.0.1").port(0).fileSystem(seededFs()).build();
        service.connect(ctx);
        try {
            var client = new FtpClient(e2eClientConfig());
            client.connect("127.0.0.1", service.localPort());
            try {
                client.setPassiveMode(false);
                exercise(client);
            } finally {
                client.disconnect();
            }
        } finally {
            service.disconnect(ctx);
        }
    }

    // ---- service ↔ service ----

    @Test
    void testServiceClientAgainstServiceServerPassive() throws Exception {
        var server = FtpServerService.builder()
                .host("127.0.0.1").port(0).fileSystem(seededFs()).build();
        server.connect(ctx);
        try {
            var client = FtpClientService.builder("127.0.0.1", server.localPort())
                .config(e2eClientConfig()).build();
            client.connect(ctx);
            try {
                exercise(client.getClient());
            } finally {
                client.disconnect(ctx);
            }
        } finally {
            server.disconnect(ctx);
        }
    }

    @Test
    void testServiceClientAgainstServiceServerActive() throws Exception {
        var server = FtpServerService.builder()
                .host("127.0.0.1").port(0).fileSystem(seededFs()).build();
        server.connect(ctx);
        try {
            var client = FtpClientService.builder("127.0.0.1", server.localPort())
                .config(e2eClientConfig()).build();
            client.connect(ctx);
            try {
                var ftpClient = client.getClient();
                ftpClient.setPassiveMode(false);
                exercise(ftpClient);
            } finally {
                client.disconnect(ctx);
            }
        } finally {
            server.disconnect(ctx);
        }
    }
}
