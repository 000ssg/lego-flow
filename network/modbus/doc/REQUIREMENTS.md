# Modbus Module — Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 131
- **Transport branches**: direct socket + DP/DF/service (D-23 keep both)
- **Dependencies**: blocks (DP/DF), service (TCP transport)
- **Standards**: Modbus Application Protocol Specification V1.1b3, Modbus TCP/IP Implementation Guide V1.0b

---

## Requirements

### MBAP Header (Protocol Layer)
1. Encode and decode the 7-byte MBAP header: Transaction ID (2 bytes), Protocol ID (2 bytes), Length (2 bytes), Unit ID (1 byte)
2. Validate Protocol ID is always 0x0000 for Modbus TCP
3. Validate field ranges: Transaction ID 0-65535, Length 0-65535, Unit ID 0-255
4. Provide factory method for request headers that auto-calculates length from PDU size

### Modbus Frame
1. Combine MBAP header with PDU (function code + data) into a complete frame
2. Defensive copy of PDU bytes on construction and access to prevent mutation
3. Extract function code from first PDU byte
4. Detect exception responses by checking bit 7 of the function code
5. Extract data portion (PDU bytes after function code)

### Codec
1. Encode complete Modbus frames to byte arrays (MBAP header + PDU)
2. Write frames to OutputStream with flush
3. Read frames from InputStream with length-prefixed parsing
4. Build request PDUs for all 9 function codes with correct binary format
5. Pack boolean arrays into bytes (LSB-first) for coil writes
6. Unpack boolean bytes back to arrays for coil/discrete input reads
7. Unpack register response bytes into unsigned 16-bit integer arrays
8. Build exception response PDUs with function code + 0x80 and exception code
9. Validate quantity ranges per function code (coils: 1-2000, registers: 1-125, etc.)

### Function Codes
1. Define all 9 standard function codes as an enum with numeric values
2. Support lookup by numeric code value
3. Generate exception codes (original code | 0x80)
4. Detect exception responses by checking bit 7
5. Recover original function code from exception code (code & 0x7F)

### Exception Handling
1. Define 6 standard Modbus exception codes: ILLEGAL_FUNCTION (01), ILLEGAL_DATA_ADDRESS (02), ILLEGAL_DATA_VALUE (03), SERVER_DEVICE_FAILURE (04), ACKNOWLEDGE (05), SERVER_DEVICE_BUSY (06)
2. Support exception code lookup by numeric value
3. ModbusException carries optional ExceptionCode for structured error reporting
4. Support chained exceptions with cause

### Client
1. High-level typed methods for all 9 function codes
2. Automatic MBAP header construction with incrementing transaction IDs
3. Response parsing: extract byte count, unpack coil/register data
4. Exception response detection: throw ModbusException with structured exception code
5. Connection state tracking (isConnected)
6. AutoCloseable for resource cleanup
7. Configurable unit ID (default: 1)

### Server
1. Accept TCP connections on configurable port with SO_REUSEADDR
2. Virtual thread per connection (Thread.ofVirtual)
3. Acceptor loop on dedicated virtual thread
4. Process requests in a loop until client disconnects or server stops
5. Dispatch PDUs to RequestHandler, return response PDUs
6. Match response MBAP transaction ID and unit ID to request
7. Graceful shutdown via volatile running flag and ServerSocket close
8. AutoCloseable for resource cleanup

### Request Handler
1. Route requests by function code to appropriate handler method
2. Handle all 9 function codes against DeviceMemory
3. Return exception response for unknown function codes (ILLEGAL_FUNCTION)
4. Return ILLEGAL_DATA_ADDRESS for out-of-bounds address ranges
5. Return SERVER_DEVICE_FAILURE for unexpected errors
6. Validate single coil write value (must be 0xFF00 or 0x0000)
7. Echo request PDU for single writes (FC 05, 06) per specification
8. Return start address + quantity for multiple writes (FC 15, 16) per specification

### Device Memory
1. Four data tables: coils, discrete inputs, holding registers, input registers
2. Configurable address space size (default: 65536)
3. Thread-safe with ReentrantReadWriteLock (multiple concurrent readers)
4. Read operations: readCoils, readDiscreteInputs, readHoldingRegisters, readInputRegisters
5. Write operations: writeCoil, writeCoils, writeHoldingRegister, writeHoldingRegisters
6. Simulation helpers: setDiscreteInput, setInputRegister (for read-only tables)
7. Address range validation on all operations
8. 16-bit value masking (& 0xFFFF) on register writes

### Data Types
1. Coil record: address (0-65535) + boolean value, factory methods on/off
2. DiscreteInput record: address (0-65535) + boolean value
3. Register record: address (0-65535) + value (0-65535), factory method of
4. InputRegister record: address (0-65535) + value (0-65535), factory method of
5. All records validate ranges in compact constructors

---

## 2026-12-07: enforce_dpdf Phase 7 — modbus service branch, A/B evaluation, decision D-23 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). Modbus
arrives with a socket branch (client + server) and two **stub** service
classes whose `doConnect` wraps/starts the socket implementations behind
fake `ModbusResult` callbacks — no real channel datapath.

### Change
- **Core extraction**: `ModbusConnection` gains the stream entry point
  `(InputStream, OutputStream, AutoCloseable)` — the socket ctor delegates
  with the socket as closeable, the service branch attaches
  `ByteTransportStreamAdapter` streams; `ModbusClient` gains the
  from-connection ctor (all 9 FC ops shared); `ModbusServer` exposes
  `serveConnection(in, out, running)` — the socket loop delegates to it.
  `RequestHandler`/`DeviceMemory` were already the transport-agnostic
  server core.
- **Service branch (built)**: `ModbusClientService` = non-blocking
  `SocketChannel` → `TcpDataChannel` → `PipelineByteTransport` →
  `ByteTransportStreamAdapter(readTimeout)` → the shared `ModbusClient`
  core; async connect via `ctx.registerChannel` + connect latch +
  `takeConnectError()`. `ModbusServerService` = `ServerSocketChannel`
  (SO_REUSEADDR, non-blocking) → `ServerDataChannel` →
  `ctx.registerServerChannel` + pipeline handler; new
  `ModbusFrameAccumulator` reassembles MBAP frames from read chunks
  (multi-frame reads, splits, malformed → cleared + throw → pipeline
  `fireError` → connection ends = socket-branch parity); per-client state
  created from both `onConnect` and first `onRead` (D-16); responses via
  `transport.send(...)` drained in `onWrite`. Stub fakes removed
  (public API change: the fake `ModbusResult` callback surface and the
  no-arg `builder()` are gone from both services).
- **Layered tests**: L2 `ModbusFrameAccumulatorTest` (8), L2
  `ModbusConnectionStreamTest` (2, over the in-memory transport pair),
  service-class unit suites (7+8), L3 `ModbusServiceBranchE2ETest` (8:
  all 9 FCs, exception propagation, bounded connect failure), A/B
  `TransportEvaluationTest` (4, tag `transport-eval`). Module: 104 → 131
  tests in 15 files.
- **Decision D-23: keep both** — the socket branch sustained >10% better
  in BOTH directions, in every run of every metric (2026-12-07, loopback
  TCP, 5 runs of 500 exchanges, identical peer per direction): client A/B
  socket 36354.27 vs service 18452.20 exchanges/s (≈1.97×; p50 0.02 vs
  0.05 ms; p99 0.07 vs 0.11 ms); server A/B socket 46225.14 vs service
  27237.13 (≈1.70×, run ranges non-overlapping); resource deltas ≈ 0
  (steady-state, no leak signal; the service branch's +10 vthread/os
  delta is the r1 processing-pool spin-up). Why: synchronous TCP
  request/response on one persistent connection — the client parks in a
  blocking read (zero thread hops) and the server answers each frame on
  its own virtual thread — vs selector → ring → parked-reader wake per
  exchange plus a longer JIT-warm path (service-client throughput ramps
  8330 → 20637 over r1–r5). Same shape as D-14 (dns), D-15 (syslog),
  D-20 (ftp), D-22 (snmp). Capability nuance documented: the socket
  client's read is unbounded (no SO_TIMEOUT); the service branch bounds
  it with `readTimeout` (default 30 s). Service branch = unified default;
  socket branch = measured high-rate alternative. The eval harness is
  KEPT in the suite as `TransportEvaluationTest` per the D-20/D-22
  keep-both precedent — rerunnable evidence.

### Verification
- `network/modbus` 131/131 green (15 test files; was 104 / 11 pre-phase)
- `ModbusServiceBranchE2ETest` 8/8: all 9 function codes over loopback
  TCP, exception propagation (ILLEGAL_DATA_ADDRESS), bounded connect
  failure (<5 s, no hang)
- `ModbusFrameAccumulatorTest` 8/8 (incl. malformed → cleared + throw);
  `ModbusConnectionStreamTest` 2/2 (L2 over the in-memory pair); unit
  suites 15/15
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 7, D-23, and the modbus measurement table.

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — A/B pointer re-scope

- `AGENTS.md` — the "Why both" A/B measurement numbers moved to a pointer at doc/ARCHITECTURE.md, Transport Branches (measurements are measurement evidence, not AGENTS-tier content).

## 2026-12-30: doc/specs pin — spec reference pinned (pointer-only) (task #48)

doc/specs/README.md is pointer-only: the Modbus Application Protocol spec is WAF-gated at the source — the README states the URL + version (V1.1b3) and the reason no local copy exists. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
