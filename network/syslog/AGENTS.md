# network / syslog — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `syslog` module implements the RFC 5424 structured syslog protocol. It provides message encoding/decoding, plus sender and collector implementations over three transports: UDP (RFC 5426), TCP with framing (RFC 6587), and TLS (RFC 5425). Every role (sender, collector) exists in **both** transport branches: the socket branch (`transport.*`, blocking sockets, virtual threads) and the DP/DF/service branch (`service.*`, manager-driven `DataChannel`s) — same codec/framing core, only the byte source/sink differs (enforce_dpdf Phase 3). Built on the `service` module for channel management and `blocks` for data processing primitives.

## Key Interfaces

- `SyslogSender` — high-level sender with UDP, TCP, and TLS factory methods; auto-populates hostname/appName
- `SyslogCollector` — high-level collector aggregating UDP and TCP listeners with builder API
- `SyslogSenderService` — DP/DF/service-branch sender: TCP via `PipelineByteTransport` (enqueue-only sends, selector writes), UDP via bound `UdpDataChannel`, TLS (RFC 5425) via `Builder.ssl(SSLContext)` → `SslPipelineByteTransport` (the shared TLS DF, enforce_dpdf R-4) with the connect gated on `flushHandshake(30s)` (handshake completion only — the queued handshake tail drains in FIFO order, D-4/D-12; WIP.md D-37); bounded connect; flush-before-close teardown (30 s, D-37)
- `SyslogCollectorService` — DP/DF/service-branch collector: TCP via manager-driven `ServerDataChannel` accept path, UDP via `UdpDataChannel` `onDatagram`, TLS via `Builder.ssl(SSLContext)` (one shared `SslByteFilter` + `SslPipelineByteTransport` per accepted client, created idempotently — the accept path is not ordered with the first read, WIP.md D-16); per-client frame decoders
- `SyslogFrameDecoder` — shared RFC 6587 incremental stream parser (auto-detects octet counting vs non-transparent from the first byte); fed by both transport branches
- `SyslogCodec` — encode/decode RFC 5424 message format (string and byte[] variants)
- `SyslogMessage` — immutable record representing a complete RFC 5424 message with builder
- `StructuredData` — immutable record for SD-ELEMENT with SD-ID and SD-PARAMs
- `Facility` — enum of all 24 facility codes (kern through local7)
- `Severity` — enum of all 8 severity levels (emergency through debug)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | RFC 5424 message model and codec: `SyslogMessage`, `SyslogCodec`, `Facility`, `Severity`, `StructuredData`, `SyslogParseException` |
| `transport` | Socket-branch transport implementations: `UdpSender`/`UdpCollector` (RFC 5426), `TcpSender`/`TcpCollector` (RFC 6587), `TlsSender`/`TlsCollector` (RFC 5425), `FramingMode` enum, shared `SyslogFraming` (outbound framing) + `SyslogFrameDecoder` (inbound framing) |
| `service` | DP/DF/service-branch implementations: `SyslogSenderService`, `SyslogCollectorService` + channel handlers |
| _(root)_ | High-level APIs: `SyslogSender`, `SyslogCollector` |

## Syslog-Specific Coding Conventions

### Message Format (RFC 5424)
```
<PRI>VERSION TIMESTAMP HOSTNAME APP-NAME PROCID MSGID STRUCTURED-DATA MSG
```

- **PRI** = facility * 8 + severity (0-191)
- **VERSION** = 1 (always, for RFC 5424)
- **NILVALUE** = `-` (used for absent optional fields)
- **TIMESTAMP** = ISO 8601 with microsecond precision and UTC offset

### Facility Codes (24 values, 0-23)
- 0-15: well-known (KERN, USER, MAIL, DAEMON, AUTH, SYSLOG, LPR, NEWS, UUCP, CRON, AUTHPRIV, FTP, NTP, AUDIT, ALERT, CLOCK)
- 16-23: local use (LOCAL0 through LOCAL7)

### Severity Levels (8 values, 0-7)
- EMERGENCY(0), ALERT(1), CRITICAL(2), ERROR(3), WARNING(4), NOTICE(5), INFO(6), DEBUG(7)

### Structured Data Escaping
- SD-ID must not contain `=`, `]`, `"`, or space
- SD-PARAM values escape `\`, `"`, and `]` with backslash prefix

### Transport Framing Modes (TCP, RFC 6587)
- **OCTET_COUNTING**: `N<SP>message` where N is byte length
- **NON_TRANSPARENT**: `message<LF>` terminated by line feed
- Framing is auto-detected per connection: digit first byte = octet counting, otherwise non-transparent. Both branches parse through the shared `SyslogFrameDecoder` (socket branch feeds chunked stream reads; service branch feeds selector read events) — do not re-implement framing per branch

### Field Length Limits (RFC 5424)
- HOSTNAME: max 255 characters
- APP-NAME: max 48 characters
- PROCID: max 128 characters
- MSGID: max 32 characters

## Thread Safety Model

- **Socket branch** — `SyslogCollector` aggregates listeners; `TcpCollector` spawns one virtual thread per accepted TCP connection; `TlsCollector` one per accepted TLS connection; `UdpCollector` runs a single virtual thread reading datagrams; `volatile boolean running` flag controls lifecycle; all transport classes implement `AutoCloseable`
- **Service branch** — channels are driven by the `SelectableChannelManager` selector; TCP messages deliver on the selector thread, UDP on the manager's processing pool — keep delivery handlers short (dispatch off). One `SyslogFrameDecoder` per accepted client, so partially read frames never leak between connections

## Sealed Type Usage

- `SyslogSender.Transport` is a sealed interface permitting `UdpTransport`, `TcpTransport`, `TlsTransport` (all private records)

## Testing Practices

- Codec tests: encode/decode round-trip for all message fields and edge cases
- Structured data tests: builder, escaping, validation, well-known SD-IDs
- Facility/Severity tests: code lookup, validation, boundary values
- Transport tests: UDP send/receive, TCP with both framing modes, framing mode enum
- `SyslogFrameDecoderTest`: L1 decoder tests — auto-detection, chunk splitting at every framing boundary, zero-length frames, malformed headers
- Integration tests: SyslogSender and SyslogCollector with loopback transport
- Parse exception tests: error messages and cause chaining
- All tests use loopback transport (no external syslog server required)
- Service-branch tests (enforce_dpdf Phase 3): L3/L4 loopback interop **across branches** — service sender ↔ socket collectors, socket senders ↔ service collector (both framing modes, multi-client isolation, bad-message tolerance); the A/B evaluation (`TransportEvaluationTest`, tag `transport-eval`) measures both branches on an identical one-way telemetry workload and publishes `EVAL syslog ...` lines
- Deadline discipline: `SenderDeadlineTest` bounds connect/handshake; one test is `@Disabled` with the D-13c platform evidence (JDK 25 / Darwin 25.6 blocking write ignores `SO_TIMEOUT`) — the service branch is the bounded path; re-derive before re-enabling
- **Transport strategy (D-15)**: both branches kept — the measured throughput delta (−75.98% sustained) exceeds the keep-both threshold, and the service branch is the only bounded-on-both-ways variant (D-13c). TLS exists in both branches: socket (`TlsSender`/`TlsCollector`) and service (`Builder.ssl(SSLContext)` on the shared TLS DF, R-4 closed in 3.7)
- **TLS cross-branch E2E** (`SyslogTlsServiceTest`, 3 tests): service sender ↔ socket `TlsCollector`, socket `TlsSender` ↔ service collector, and the full DP/DF loop (service ↔ service) — same embedded self-signed EC P-256 key on both sides (`TestSsl`, module-local copy of the service module's fixture). **Load-tolerance budgets (D-37, the D-31/D-33 policy)**: handshake-completion wait 30 s, teardown flush 30 s, receive latches 30 s, class backstop `@Timeout(120)` — a test that legitimately burns every budget (5 s TCP connect + 30 s handshake + 30 s latch + 30 s teardown flush = 95 s) must finish with the real failure, not be cut off. CI run 130773133753: `testServiceToServiceTlsLoop` failed with "syslog TLS handshake failed" and NO engine failure — `SslPipelineByteTransport.flushHandshake`'s completion path added a 1 ms outbound-drain wait that raced the selector's write-task pickup (the client's TLS 1.3 `Finished` is queued in `onRead` just before the latch); reproduced 8×/55 locally under 17 CPU hogs, 30×/30 clean after the gate was restricted to handshake completion
- **Accept-path ordering (D-16)**: the manager's accept path runs on the connection pool and registers the client key before firing `onConnect`, so the first read can dispatch ahead of it — per-client state in the TLS handler is created through `computeIfAbsent` from both events; a manager-level reorder was tried and reverted (it broke the DNS server service branch, which needs the key registered at its first send inside `onConnect`)
- **JDK 25.0.3-tem gotcha (D-13d)**: javac rejects capturing a `for`-loop variable in a lambda in the loop body (legal Java per JLS 4.12.2) — copy loop variables to a `final` local before capturing them
- Test count: 154 (18 files)
