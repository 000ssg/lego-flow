# Telnet Gateway — Requirements

## Requirements

### Gateway Core
1. Bridge TelnetConnection to Terminal
2. Strip IAC commands from inbound data before feeding terminal
3. Escape IAC bytes in outbound data from terminal
4. Automatic flush after each feed

### Option Negotiation
1. Auto-negotiate ECHO (enabled by default)
2. Auto-negotiate SUPPRESS_GO_AHEAD (enabled by default)
3. TTYPE negotiation — respond with terminal type
4. NAWS negotiation — update terminal dimensions

### Echo Control
1. Echo enabled by default
2. setEchoEnabled(false) to disable
3. Echo responds to DO/DONT negotiation

### Events
1. GatewayListener for CONNECTED, NEGOTIATED, RESIZED, TTYPE_EXCHANGED, DISCONNECTED

### Configuration
1. Custom OptionNegotiator via builder
2. Custom writer via builder

## Test Coverage
- TelnetGatewayTest — feed/echo, negotiation, TTYPE, NAWS, send, IAC escape (62)
- TelnetConnectionPairTest — L2 in-memory pair: IAC round trip, negotiation, subnegotiation (3)
- TelnetClientServiceTest / TelnetServerServiceTest — service-class unit suites (7 + 8)
- TelnetServiceBranchE2ETest — L3 service branch over loopback (8)
- TransportEvaluationTest — A/B transport evaluation, tag `transport-eval` (4)
- Total tests: 92 (6 files)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (terminal-framework agent) |
| Agent tokens | ~45K |
| Agent tool calls | ~35 |
| Agent wall time | ~18 min |
| Files created/modified | 5 |
| Lines added/removed | +350 / -0 |
| Tests added | 9 (total: 9) |

## 2026-12-07: enforce_dpdf Phase 8 — service branch built, A/B evaluation, decision D-24 (keep both)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). Telnet
arrived with a socket branch (`TelnetClient` reader thread, `TelnetServer`
virtual thread per session) and the transport-agnostic shared core
(`TelnetConnection` byte[] feed + `Consumer<byte[]>` writer;
`TelnetGateway` feed/send). **No core extraction was needed** — the
phase was a pure service-branch build.

### Change
- **Service branch (built)**: `TelnetClientService` = non-blocking
  `SocketChannel` → `TcpDataChannel` → `PipelineByteTransport` → own
  `TelnetConnection` wired exactly like the socket client (auto-
  negotiation, data/command/subnegotiation callbacks; bounded connect
  default 5 s, bounded read default 30 s). `TelnetServerService` =
  `ServerSocketChannel` → `ServerDataChannel` → `ctx.registerServerChannel`
  + pipeline handler; per-client `ClientState` (transport + per-client
  `TelnetGateway` over a fresh `TerminalFactory` terminal + active flag)
  created from BOTH `onConnect` and first `onRead` (D-16); responses via
  `transport.send` drained in `onWrite`; `onSession`/`onDisconnected`
  callbacks mirror the socket server. New `lego-flow-service` dependency
  (pom + build.gradle in sync).
- **In-phase bug fixes (documented, behavior-only)**: (1) the socket
  `TelnetClient` reader loop called `connection.feed` without
  `connection.flush` — `TelnetParser` accumulates data until flush/IAC,
  so pure-text data never reached the `onData` callbacks; feed+flush
  added. (2) `TelnetServerService.doConnect` validates the terminal type
  up front (`TerminalFactory.lookup`) — terminal modules self-register in
  a static initializer, and the socket branch's silent per-session death
  on an unregistered type is not replicated.
- **Layered tests**: L2 `TelnetConnectionPairTest` (3), service-class
  unit suites (7+8), L3 `TelnetServiceBranchE2ETest` (8: echo incl. the
  RFC 856 CRLF→LF text-mode normalization, IAC survival, DM sync, TTYPE
  subnegotiation, concurrent sessions, teardown, bounded connect failure,
  4 KB chunk), A/B `TransportEvaluationTest` (4, tag `transport-eval`).
  Module: 62 → 92 tests in 6 files.
- **Decision D-24: keep both** — the socket branch sustained >10% better
  in BOTH directions, in every run of every metric (2026-12-07, loopback
  TCP, 5 runs of 400 × 256-byte echo round trips, identical peer per
  direction): client A/B socket 31501.33 vs service 18876.61 exchanges/s
  (≈1.67×; p50 0.03 vs 0.05 ms; p99 0.06 vs 0.10 ms); server A/B socket
  31385.27 vs service 17353.55 (≈1.81×, run ranges non-overlapping);
  resource deltas ≈ 0 (steady-state, no leak signal). Why: the socket
  branch's per-session reader thread does a blocking read straight into
  the parser (zero thread hops) vs selector → onRead → parser → callback
  per exchange plus a longer JIT-warm path (service-client throughput
  ramps 9845 → 19045 over r1–r5). Same shape as D-14 (dns), D-15
  (syslog), D-20 (ftp), D-22 (snmp), D-23 (modbus). The eval harness is
  KEPT in the suite as `TransportEvaluationTest` per the keep-both
  precedent — rerunnable evidence.

### Verification
- `network/telnet/telnet-gateway` 92/92 green (6 test files; was 62 / 1
  pre-phase)
- `TelnetServiceBranchE2ETest` 8/8 over loopback TCP (bounded connect
  failure <5 s, no hang)
- `TelnetConnectionPairTest` 3/3 (L2 over the in-memory transport pair);
  service-class unit suites 15/15
- Full `./gradlew test` graph + `mvn install -pl '!benchmarks'` verified

See WIP.md Phase 8, D-24, and the telnet measurement table.

---

**Last Updated**: 2026-12-07
