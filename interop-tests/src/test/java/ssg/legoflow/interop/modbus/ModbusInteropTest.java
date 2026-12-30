package ssg.legoflow.interop.modbus;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.modbus.client.ModbusClient;
import ssg.legoflow.network.modbus.protocol.ModbusException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Interoperability test: Lego Flow Modbus client ↔ pymodbus reference
 * device.
 *
 * <p>Reference stack: the {@code modbus-server} container (pymodbus
 * 3.17.0 — the de-facto industry Modbus stack — built from
 * {@code docker/modbus-server}, listening on the standard port 502
 * internally, published as custom host port 5020 so the reference-side
 * port is standard and the host-side port avoids the privileged-port
 * coupling of the GH-hosted runner). A single device is registered for
 * unit id 1 (the lego client's default); every request PDU is logged by
 * the reference (the {@code trace_pdu} hook) so a failed run has the
 * reference-side view of the exchange in {@code docker logs modbus-test}.
 *
 * <p>Order independence: JUnit's deterministic-but-unordered method run
 * order must not let one test's write read another test's state (the
 * filetransfer one-login-per-session lesson). The regions are therefore
 * owned: the initial-state reads touch ONLY regions no write test writes
 * (coils 16..31 — no test writes there; discrete inputs and input
 * registers are READ-ONLY tables per the Modbus data model — no write
 * function code exists for them; holding registers 16..23 — the write
 * tests use 0..15 only), and each write test owns a disjoint write
 * sub-range (coil 8; coils 9..15; register 8; registers 9..11; FC 23
 * reads 14..15 and writes 12..13) and re-establishes/reads its own
 * state.
 *
 * <p>Reference initial values (PDU addresses, 0-based — verified live
 * before pinning): coils 0..31 alternating (bit0 = addr0, LSB-first),
 * discrete inputs 0..31 all true, input registers 0..7 =
 * 1,2,3,4,5,6,7,0, holding registers 0..23 =
 * 0x1111,0x2222,...,0x8888, 0x9999,0xAAAA,0xBBBB,0xCCCC,0xDDDD,0xEEEE,
 * 0xFFFF,0x0000, 0x0001,...,0x0008.
 *
 * <p>Configuration via system properties:
 *   interop.modbus.host (default: localhost)
 *   interop.modbus.port (default: 5020 — the custom host port the
 *   compose file publishes; the container stays on 502 internally)
 */
@Tag("interop-iot")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModbusInteropTest {

    private final String host = System.getProperty("interop.modbus.host", "localhost");
    private final int port = Integer.parseInt(System.getProperty("interop.modbus.port", "5020"));

    private ModbusClient client;

    @BeforeAll
    void connect() throws Exception {
        // unit id 1 — the device registered by the reference (the lego
        // client's default)
        this.client = new ModbusClient(host, port, 1);
        assertThat(client.isConnected()).isTrue();
    }

    @AfterAll
    void disconnect() throws Exception {
        if (client != null) {
            client.close();
        }
    }

    /**
     * Asserts that every coil in the read window equals {@code expected}
     * (AssertJ 3.24 has no allTrue()/allFalse() for boolean[]).
     */
    private void assertCoils(int startAddress, int quantity, boolean expected) throws Exception {
        boolean[] coils = client.readCoils(startAddress, quantity);
        assertThat(coils).as("coils %d..%d", startAddress, startAddress + quantity - 1)
                .hasSize(quantity);
        for (int i = 0; i < quantity; i++) {
            assertThat(coils[i]).as("coil at address %d", startAddress + i).isEqualTo(expected);
        }
    }

    // ── initial state of the reference (regions no write test touches) ──

    @Test
    void testReadCoilsInitialState() throws Exception {
        // no test writes coils 16..31 — the reference's alternating
        // pattern (even address = true, LSB-first packing) is stable
        boolean[] coils = client.readCoils(16, 16);
        assertThat(coils).hasSize(16);
        for (int i = 0; i < 16; i++) {
            assertThat(coils[i]).as("coil at address %d", 16 + i)
                    .isEqualTo((16 + i) % 2 == 0);
        }
    }

    @Test
    void testReadDiscreteInputsInitialState() throws Exception {
        // discrete inputs are a READ-ONLY table (no write FC) — the
        // reference's all-true values are stable across the suite
        // (AssertJ 3.24 predates allTrue() — per-element check)
        boolean[] inputs = client.readDiscreteInputs(0, 32);
        assertThat(inputs).hasSize(32);
        for (int i = 0; i < 32; i++) {
            assertThat(inputs[i]).as("discrete input at address %d", i).isTrue();
        }
    }

    @Test
    void testReadInputRegistersInitialState() throws Exception {
        // input registers are a READ-ONLY table (FC 04 only)
        int[] registers = client.readInputRegisters(0, 8);
        assertThat(registers).containsExactly(1, 2, 3, 4, 5, 6, 7, 0);
    }

    @Test
    void testReadHoldingRegistersInitialState() throws Exception {
        // the write tests use holding registers 0..15 only — 16..23 keep
        // the reference's initial values across the suite
        int[] registers = client.readHoldingRegisters(16, 8);
        assertThat(registers).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }

    // ── writes (each test owns a disjoint sub-range) ──

    @Test
    void testWriteSingleCoil() throws Exception {
        // owns coil 8 — write → read-back → restore, in this order, so
        // the reference state does not depend on the test order
        client.writeSingleCoil(8, true);
        assertThat(client.readCoils(8, 1)[0]).as("coil 8 after ON write").isTrue();
        client.writeSingleCoil(8, false);
        assertThat(client.readCoils(8, 1)[0]).as("coil 8 after OFF write").isFalse();
    }

    @Test
    void testWriteSingleRegister() throws Exception {
        // owns register 8
        client.writeSingleRegister(8, 0xBEEF);
        assertThat(client.readHoldingRegisters(8, 1)).containsExactly(0xBEEF);
    }

    @Test
    void testWriteMultipleCoils() throws Exception {
        // owns coils 9..15
        client.writeMultipleCoils(9, new boolean[]{true, true, true, true, true, true, true});
        assertCoils(9, 7, true);
        client.writeMultipleCoils(9, new boolean[7]);
        assertCoils(9, 7, false);
    }

    @Test
    void testWriteMultipleRegisters() throws Exception {
        // owns registers 9..11
        client.writeMultipleRegisters(9, new int[]{100, 200, 300});
        assertThat(client.readHoldingRegisters(9, 3)).containsExactly(100, 200, 300);
    }

    @Test
    void testReadWriteMultipleRegisters() throws Exception {
        // owns registers 12..15: FC 23 atomically reads 14..15 (the
        // reference's initial values there: 0xFFFF, 0x0000) and writes
        // 12..13 in one exchange
        int[] readBack = client.readWriteMultipleRegisters(14, 2, 12, new int[]{0x7777, 0x8888});
        assertThat(readBack).containsExactly(0xFFFF, 0x0000);
        assertThat(client.readHoldingRegisters(12, 2)).containsExactly(0x7777, 0x8888);
    }

    @Test
    void testOutOfRangeReadRaisesIllegalDataAddress() {
        // the reference's holding block ends at 23 — reading 1000..1001
        // must come back as the standard exception frame (function code |
        // 0x80, exception code 02 = ILLEGAL DATA ADDRESS), which the lego
        // client surfaces as a ModbusException with the decoded code
        assertThatThrownBy(() -> client.readHoldingRegisters(1000, 2))
                .isInstanceOfSatisfying(
                        ModbusException.class,
                        e -> assertThat(e.exceptionCode())
                                .isEqualTo(ModbusException.ExceptionCode.ILLEGAL_DATA_ADDRESS)
                );
    }
}
