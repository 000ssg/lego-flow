package ssg.legoflow.network.modbus.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ssg.legoflow.network.modbus.client.service.ModbusClientService;
import ssg.legoflow.network.modbus.protocol.ModbusException;
import ssg.legoflow.network.modbus.server.DeviceMemory;
import ssg.legoflow.network.modbus.server.ModbusServerService;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * L3 E2E for the Modbus service branch (enforce_dpdf Phase 7): service
 * client ↔ service server over loopback TCP — the full function-code
 * surface (FC 01-06, 15, 16, 23), exception responses, and the
 * bounded-failure behavior (a non-listening server must fail the
 * connect within the budget, not hang).
 *
 * <p>Lifecycle mirrors the other service-branch E2E suites: one
 * manager-driven rig per test, loopback only.
 */
@Timeout(90)
class ModbusServiceBranchE2ETest {

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private ModbusServerService server;
    private ModbusClientService client;
    private DeviceMemory memory;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        memory = new DeviceMemory();
        memory.writeHoldingRegisters(0, new int[]{11, 22, 33, 44, 55});
        memory.writeCoil(0, true);
        memory.writeCoil(1, false);
        memory.setDiscreteInput(5, true);
        memory.setInputRegister(10, 987);

        server = ModbusServerService.builder("127.0.0.1", 0)
                .name("e2e-modbus-server")
                .deviceMemory(memory)
                .build();
        server.connect(ctx);

        client = ModbusClientService.builder("127.0.0.1", server.localPort())
                .name("e2e-modbus-client")
                .connectTimeout(30000)
                .readTimeout(30000)
                .build();
        client.connect(ctx);
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    void testReadHoldingRegisters() throws Exception {
        int[] values = client.getClient().readHoldingRegisters(0, 5);
        assertThat(values).containsExactly(11, 22, 33, 44, 55);
    }

    @Test
    void testWriteSingleRegisterAndVerify() throws Exception {
        client.getClient().writeSingleRegister(0, 4242);
        int[] values = client.getClient().readHoldingRegisters(0, 1);
        assertThat(values).containsExactly(4242);
    }

    @Test
    void testCoilReadAndWrite() throws Exception {
        boolean[] coils = client.getClient().readCoils(0, 2);
        assertThat(coils).containsExactly(true, false);

        client.getClient().writeSingleCoil(1, true);
        coils = client.getClient().readCoils(0, 2);
        assertThat(coils).containsExactly(true, true);

        client.getClient().writeMultipleCoils(0, new boolean[]{false, false});
        coils = client.getClient().readCoils(0, 2);
        assertThat(coils).containsExactly(false, false);
    }

    @Test
    void testDiscreteInputsAndInputRegisters() throws Exception {
        boolean[] inputs = client.getClient().readDiscreteInputs(5, 1);
        assertThat(inputs).containsExactly(true);

        int[] regs = client.getClient().readInputRegisters(10, 1);
        assertThat(regs).containsExactly(987);
    }

    @Test
    void testWriteMultipleRegisters() throws Exception {
        client.getClient().writeMultipleRegisters(100, new int[]{7, 8, 9});
        int[] values = client.getClient().readHoldingRegisters(100, 3);
        assertThat(values).containsExactly(7, 8, 9);
    }

    @Test
    void testReadWriteMultipleRegisters() throws Exception {
        client.getClient().writeMultipleRegisters(200, new int[]{1, 2});
        int[] readBack = client.getClient().readWriteMultipleRegisters(
                200, 2, 300, new int[]{50, 60});
        assertThat(readBack).containsExactly(1, 2);
        assertThat(client.getClient().readHoldingRegisters(300, 2))
                .containsExactly(50, 60);
    }

    @Test
    void testExceptionResponsePropagates() throws Exception {
        // The server serves a 100-address table; reading past it is an
        // illegal data address — the service client must surface the
        // Modbus exception, not hang or misparse.
        var smallServer = ModbusServerService.builder("127.0.0.1", 0)
                .name("e2e-modbus-small")
                .deviceMemory(new DeviceMemory(100))
                .build();
        smallServer.connect(ctx);
        var smallClient = ModbusClientService.builder("127.0.0.1", smallServer.localPort())
                .name("e2e-modbus-small-client")
                .connectTimeout(30000)
                .readTimeout(30000)
                .build();
        smallClient.connect(ctx);
        try {
            assertThatThrownBy(() -> smallClient.getClient().readHoldingRegisters(50, 100))
                    .isInstanceOf(ModbusException.class)
                    .hasMessageContaining("ILLEGAL_DATA_ADDRESS");
        } finally {
            smallClient.disconnect(ctx);
            smallServer.disconnect(ctx);
        }
    }

    @Test
    void testConnectToNonListeningServerFailsBounded() throws Exception {
        // A closed loopback port refuses the connect: the service must
        // fail within the connect budget, not hang (PLAN: no unbounded
        // waits).
        int freePort = freePort();
        var flaky = ModbusClientService.builder("127.0.0.1", freePort)
                .name("e2e-modbus-flaky")
                .connectTimeout(500)
                .build();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> flaky.connect(ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Modbus");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs).isLessThan(5000);
    }

    /** A free loopback port (no listener behind it). */
    private static int freePort() throws java.io.IOException {
        try (var s = java.nio.channels.ServerSocketChannel.open()) {
            s.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            return ((java.net.InetSocketAddress) s.getLocalAddress()).getPort();
        }
    }
}
