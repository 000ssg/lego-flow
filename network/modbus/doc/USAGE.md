# modbus — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-23) — the socket branch is
sustained >10% better in every run of every metric (400 holding-register
reads + 100 multi-register writes per run); the service branch
(`ModbusClientService`/`ModbusServerService`) remains the unified
default.

## Entry Points

| Class | Role |
|-------|------|
| `ModbusServer` | `new ModbusServer(port, memory)` + `start()`; `localPort()`, pluggable `RequestHandler` |
| `DeviceMemory` | The four quad stores: coils, discrete inputs, holding registers, input registers |
| `ModbusClient` | `readCoils`, `readHoldingRegisters`, `writeSingleRegister`, `writeMultipleRegisters`, … |
| `ModbusCodec` / `ModbusFrame` / `MbapHeader` | MBAP header + PDU wire format; `FunctionCode` enum |
| `ModbusFrameAccumulator` | Stream reassembly of TCP-framed MBAP packets |

## Scenarios

### Read/write over a local server

```java
var memory = new DeviceMemory();
var server = new ModbusServer(0, memory);
server.start();

var client = new ModbusClient("127.0.0.1", server.localPort(), 1); // unit 1
client.writeMultipleRegisters(0, new int[] {10, 20, 30});
int[] regs = client.readHoldingRegisters(0, 3);
```

### Multi-unit devices

`ModbusClient(host, port, unitId)` — the unit id rides in the MBAP
header, so one TCP connection can address several logical devices
behind a gateway (`DeviceMemory` per unit on the server side).

## Demos

In the `demos` module (`ssg.legoflow.network.modbus.demo`):
`DemoModbusAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
