# network / modbus — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `modbus` module implements Modbus TCP (MBAP/TCP) for industrial device communication. It provides both client and server implementations, built on the `service` module for TCP transport and `blocks` for data processing primitives.

## Key Interfaces

- `ModbusClient` — high-level client with typed methods for all 9 function codes (both branches share it)
- `ModbusConnection` — stream-seam connection: frame send/receive over any InputStream/OutputStream + closeable, transaction ID tracking (socket branch passes the socket streams; the service branch passes `ByteTransportStreamAdapter` streams)
- `ModbusClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelineByteTransport` → stream adapter → the shared `ModbusClient` core; bounded connect (default 5 s) and read (default 30 s)
- `ModbusServer` — socket-branch TCP server using virtual threads, one thread per connection
- `ModbusServerService` — DP/DF/service-branch server: `ServerDataChannel` registered with the service manager, per-client `ModbusFrameAccumulator` + `RequestHandler` pipeline
- `RequestHandler` — processes request PDUs against DeviceMemory, returns response PDUs
- `DeviceMemory` — thread-safe in-memory store for all four Modbus data tables
- `ModbusCodec` — encodes/decodes Modbus TCP frames (MBAP header + PDU) over streams
- `MbapHeader` — 7-byte MBAP header record (transaction ID, protocol ID, length, unit ID)
- `ModbusFrame` — complete frame record (MBAP header + PDU) with defensive copy semantics
- `FunctionCode` — enum of all 9 supported Modbus function codes with exception code support

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Wire protocol: MBAP header, frame, codec, function codes, exception handling, `ModbusFrameAccumulator` (service-branch inbound reassembly) |
| `client` | Client implementation: ModbusClient (high-level API), ModbusConnection (stream seam) |
| `client.service` | Service-branch client: ModbusClientService, ModbusClientChannelHandler |
| `server` | Server implementation: ModbusServer (socket branch), ModbusServerService + ModbusServerChannelHandler (service branch), RequestHandler, DeviceMemory |
| `data` | Data type records: Coil, DiscreteInput, Register, InputRegister with validation |

## Modbus-Specific Coding Conventions

### Function Codes (all 9)
- READ_COILS (0x01), READ_DISCRETE_INPUTS (0x02), READ_HOLDING_REGISTERS (0x03), READ_INPUT_REGISTERS (0x04)
- WRITE_SINGLE_COIL (0x05), WRITE_SINGLE_REGISTER (0x06)
- WRITE_MULTIPLE_COILS (0x0F), WRITE_MULTIPLE_REGISTERS (0x10)
- READ_WRITE_MULTIPLE_REGISTERS (0x17)

### Data Model (Four Tables)
- **Coils** (00001-09999) — single-bit, read/write (FC 01, 05, 15)
- **Discrete Inputs** (10001-19999) — single-bit, read-only (FC 02)
- **Holding Registers** (40001-49999) — 16-bit, read/write (FC 03, 06, 16, 23)
- **Input Registers** (30001-39999) — 16-bit, read-only (FC 04)

### Transport Branches (D-23: keep both)
- **One core, two byte paths**: `ModbusClient` (client) and `RequestHandler`/`DeviceMemory` (server) are shared; the socket branch feeds them `Socket` streams, the service branch feeds them `PipelineByteTransport`-backed streams / `ModbusFrameAccumulator`. Never duplicate protocol logic per branch.
- **Why both**: the SCADA-polling A/B (`TransportEvaluationTest`, tag `transport-eval`) measured a consistent socket-branch lead in every run of every metric — synchronous request/response with zero thread hops vs selector → ring → parked-reader wake (the measurements are in doc/ARCHITECTURE.md, Transport Branches). The socket branch stays as the high-rate alternative; the service branch is the unified default.
- **Service-branch reads are bounded** (`readTimeout`, default 30 s) — do NOT simplify the client to `receive`+`SO_TIMEOUT`-style blocking on the channel (D-13a); the stream adapter's SOTE-on-timeout is the contract.
- **Malformed inbound frame = connection ends**: the accumulator clears its buffer and throws; the pipeline routes it to `onError` → `onDisconnect` — parity with the socket branch's catch-and-`return` in `serveConnection`.
- **Per-client state from BOTH `onConnect` and first `onRead`** (D-16 — the manager may deliver the first read before the connect callback); `onDisconnect` removes state and closes the transport.
- **Capability nuance**: the socket client's read is unbounded (no SO_TIMEOUT — a hung peer pins its virtual thread); the service branch bounds it. Document, don't "fix" by removing the bound.

### Exception Codes (6 standard)
- ILLEGAL_FUNCTION (01), ILLEGAL_DATA_ADDRESS (02), ILLEGAL_DATA_VALUE (03)
- SERVER_DEVICE_FAILURE (04), ACKNOWLEDGE (05), SERVER_DEVICE_BUSY (06)

### MBAP Header Structure
- Transaction ID (2 bytes) — matches request to response
- Protocol ID (2 bytes) — always 0x0000 for Modbus TCP
- Length (2 bytes) — remaining byte count (Unit ID + PDU)
- Unit ID (1 byte) — identifies the target device (0-255)

### Wire Format
- All multi-byte values are big-endian (network byte order)
- Coil ON = 0xFF00, OFF = 0x0000 for single coil writes
- Boolean packing: LSB-first within each byte for coil/discrete read responses

## Thread Safety Model

- `DeviceMemory` uses `ReentrantReadWriteLock` for concurrent access
- `ModbusServer` spawns one virtual thread per accepted connection
- `ModbusConnection` uses `AtomicInteger` for transaction ID generation
- Server acceptor loop runs on its own virtual thread
- Service branch: `ModbusServerChannelHandler` keeps per-client state in a `ConcurrentHashMap<DataChannel, ClientState>`; each `ModbusFrameAccumulator` is single-threaded (fed only from its own channel's read events, which the manager serializes); responses are written through `PipelineByteTransport` (write-ordering invariant, D-4)

## Testing Practices

- Unit tests for MBAP header: encode/decode round-trip, boundary values, validation
- Unit tests for codec: all 9 function code PDU builders, boolean pack/unpack, register unpack
- Frame tests: creation, exception detection, defensive copy, equality
- Function code tests: lookup, exception codes, round-trip
- Exception code tests: all 6 standard codes, lookup by value
- Data type tests: Coil, DiscreteInput, Register, InputRegister with validation
- All tests use loopback transport (no external devices required)
- L2 frame reassembly: `ModbusFrameAccumulatorTest` (multi-frame chunks, splits, malformed → cleared + throw)
- L2 stream seam: `ModbusConnectionStreamTest` over the service module's in-memory transport pair
- Service-branch unit suites: `ModbusClientServiceTest` / `ModbusServerServiceTest` (builder, state, descriptor; bounded-failure covered by the E2E rig)
- L3 E2E: `ModbusServiceBranchE2ETest` — service client ↔ service server over loopback, all 9 FCs, exception propagation, bounded connect failure (manager rig: `SelectableChannelManager` on `DefaultServiceContext`, clients torn down BEFORE the rig)
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-23, asserts correctness/sanity only, never an A/B ordering
