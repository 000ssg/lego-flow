# network / telnet / gateway — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../../AGENTS.md).

## Module Purpose

Bridges Telnet protocol to terminal emulators. The gateway sits between the network transport and the terminal: it strips IAC commands from inbound data before feeding the terminal, and escapes IAC bytes in outbound data from the terminal.

## Key Classes

- `TelnetGateway` — protocol ↔ terminal bridge: IAC stripping inbound, IAC escaping outbound, option handlers, sealed `GatewayEvent` hierarchy (shared core, both branches)
- `TelnetClient` / `TelnetServer` — socket branch (reader thread / virtual thread per session)
- `TelnetClientService` — DP/DF/service-branch client: `TcpDataChannel` → `PipelineByteTransport` → own `TelnetConnection` (bounded connect, default 5 s; bounded read, default 30 s)
- `TelnetServerService` — DP/DF/service-branch server: `ServerDataChannel` registered with the manager, per-client `ClientState` = transport + per-client `TelnetGateway` over a fresh `TerminalFactory` terminal

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `gateway` | `TelnetGateway` (shared core), `TelnetClient` / `TelnetServer` (socket branch) |
| `gateway.service` | `TelnetClientService` + `TelnetClientChannelHandler`, `TelnetServerService` + `TelnetServerChannelHandler` (service branch) |

## Dependencies

- `telnet-base` — TelnetConnection, TelnetParser, TelnetCommand, TelnetOption
- `telnet-negotiation` — OptionNegotiator, GatewayNegotiator, TTYPEHandler, NAWSHandler
- `terminals-base` — Terminal interface, TerminalConfig, TerminalFactory
- `lego-flow-service` — DataChannel pipeline, SelectableChannelManager (service branch)

## Telnet-Specific Coding Conventions

### Transport Branches (D-24: keep both)
- **One core, two byte paths**: `TelnetConnection` (byte[] feed + `Consumer<byte[]>` writer) and `TelnetGateway` (feed/send) are shared; the socket branch feeds them socket-stream bytes, the service branch feeds them manager-driven channel reads. Never duplicate protocol logic per branch.
- **feed + flush is the contract**: `TelnetParser` accumulates application data and delivers it only on `flush()` or an IAC byte — every reader loop / pump / channel handler must call `feed()` AND `flush()` per chunk (the socket `TelnetClient` reader loop was missing the flush — pure-text data never reached `onData`; fixed in enforce_dpdf Phase 8).
- **Inbound is fed directly; the ring is outbound-only**: the service client/server handlers feed the connection/gateway straight from `onRead` chunks (the pipeline-codec contract) — `PipelineByteTransport.send` is used only for responses, drained in `onWrite`.
- **Why both**: the echo-stream A/B (`TransportEvaluationTest`, tag `transport-eval`) measured the socket branch ≈1.67× (client) / ≈1.81× (server) better in every run of every metric — the socket branch's per-session reader thread does a blocking read straight into the parser (zero thread hops) vs selector → onRead → parser → callback per exchange. The socket branch stays as the high-rate alternative; the service branch is the unified default (manager-driven lifecycle, no self-owned acceptor/reader threads).
- **Terminal-type registration is a static-init dependency**: terminal modules (e.g. `VT100Terminal`) register with `TerminalFactory` in a static initializer — the class must be loaded before `create()`. `TelnetServerService.doConnect` fails fast (`IllegalArgumentException`) on an unregistered type; the socket branch's silent per-session death is not replicated.
- **Capability nuance**: in text mode (BINARY not negotiated) the gateway normalizes inbound CRLF → LF and expands outbound LF → CRLF (RFC 856) — an echo of `"x\r\n"` is 1 byte shorter than sent.

### Thread Safety Model
- `TelnetGateway`/`TelnetConnection` are per-session single-consumer objects (one gateway per connection, both branches)
- Service branch: `TelnetServerChannelHandler` keeps per-client state in a `ConcurrentHashMap<DataChannel, ClientState>`; each gateway is fed only from its own channel's read events (the manager serializes); responses are written through `PipelineByteTransport` (write-ordering invariant, D-4)
- Per-client state is created from BOTH `onConnect` and first `onRead` (D-16); `onDisconnect` removes state, closes the transport, and fires the disconnection listener

## Testing Practices

- `TelnetGatewayTest` — feed/echo, negotiation, TTYPE, NAWS, send, IAC escape, null safety (62 tests)
- L2 `TelnetConnectionPairTest` — `TelnetConnection` pair over the in-memory `ByteTransport` pair (IAC round trip, negotiation, subnegotiation)
- Service-class unit suites: `TelnetClientServiceTest` / `TelnetServerServiceTest` (builder, state, descriptor; bounded-failure covered by the E2E rig)
- L3 E2E: `TelnetServiceBranchE2ETest` — service client ↔ service server over loopback (echo, IAC survival, DM sync, TTYPE subnegotiation, concurrent sessions, teardown, bounded connect failure, 4 KB chunk); manager rig torn down with clients BEFORE the rig; `@BeforeAll` loads `VT100Terminal` for `TerminalFactory` registration
- **One send per Collector (D-31)**: the E2E `Collector` has a fixed-size
  sink for the expected echo — send the payload ONCE per collector
  (register → send, the shape of every data test). The old
  `testEchoRoundTrip` double-send let both echoes arrive coalesced in
  one TCP segment (26 bytes > the 13-byte sink), overflowed the
  `arraycopy`, killed the callback on the selector thread, and the latch
  never fired — a segmentation-dependent flake (CI 129734488109, ≈37 %
  local). The `Collector` is now overfill-tolerant (copies up to
  capacity, ignores the excess) as a backstop.
- L3 E2E socket branch: `TelnetSocketBranchE2ETest` — socket client ↔ socket server over loopback (echo round trip with CRLF normalization, IAC byte survival, connection handler + session listener with server-socket port assertions, builder/accessor surface, bounded 500 ms connect failure, double-start)
- Service-branch send guards: `TelnetClientServiceTest` — send/sendBytes/sendCommand/sendNegotiate/sendSubnegotiation before connect all fail fast ("not connected")
- A/B transport evaluation: `TransportEvaluationTest` (tag `transport-eval`) — evidence for D-24, asserts correctness/sanity only, never an A/B ordering
- Test count: 104 (7 files)
