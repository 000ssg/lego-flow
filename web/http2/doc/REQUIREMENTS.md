# HTTP/2 Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: June 24, 2026
- **Purpose**: Full HTTP/2 (RFC 7540 / RFC 9113) implementation with HPACK, stream multiplexing, flow control, server push, and H2c upgrade

---

## Initial Commit — HTTP/2 Module Implementation

### Original Request

> "Implement a full HTTP/2 module for the Lego Flow framework. The module should comply with RFC 7540 and RFC 9113, provide binary framing with all 10 frame types, HPACK header compression (static table, dynamic table, Huffman coding), stream multiplexing with connection-level and stream-level flow control, server push via PUSH_PROMISE, and H2c upgrade from HTTP/1.1. The module must bridge to the existing HttpRouter so existing handlers require no changes, and must plug into the http module's feature system via HttpFeatureCategory.HTTP2. Use virtual threads for stream processing."

### Reformulated Requirements

1. Full RFC 7540 / RFC 9113 compliance — binary framing, frame type handling, stream states, connection preface
2. All 10 frame types implemented: DATA, HEADERS, PRIORITY, RST_STREAM, SETTINGS, PUSH_PROMISE, PING, GOAWAY, WINDOW_UPDATE, CONTINUATION
3. HPACK header compression (RFC 7541) — static table (61 entries per Appendix A), dynamic table with configurable max size, Huffman encoding/decoding
4. Stream state machine per RFC 7540 §5: IDLE → OPEN → HALF_CLOSED_LOCAL / HALF_CLOSED_REMOTE → CLOSED
5. Stream multiplexing — concurrent streams over a single TCP connection with SETTINGS_MAX_CONCURRENT_STREAMS enforcement
6. Flow control at both connection and stream levels — WINDOW_UPDATE frames emitted automatically as receive buffers are consumed
7. Server push — PUSH_PROMISE frames, configurable per server profile
8. H2c upgrade — intercept HTTP/1.1 requests with `Upgrade: h2c` header, complete handshake, hand off to Http2Connection
9. Bridge to HttpRouter — Http2RequestAdapter converts HTTP/2 pseudo-headers to HttpRequest, routes through HttpRouter, serializes HttpResponse back to HEADERS + DATA frames
10. Http2Feature plugs into http module's feature system via HttpFeatureCategory.HTTP2
11. Virtual threads — one virtual thread per stream for data processing; frame-reading loop remains non-blocking
12. Standard profiles: SERVER_DEFAULT, SERVER_PUSH_ENABLED, CLIENT_DEFAULT
13. 31 source files across 9 packages; 168 tests

### Final Design Decisions

- **Self-contained framing layer** — `Http2FrameCodec` encodes/decodes raw bytes with no transport dependency, enabling isolated unit testing of all frame types
- **HPACK static table as singleton constant** — the 61-entry static table never changes (RFC 7541 Appendix A); it is shared across all connections; dynamic table is per-connection
- **Virtual threads per stream** — the frame-reading loop dispatches each stream's processing onto a new virtual thread; this avoids head-of-line blocking within the JVM while keeping the frame reader tight
- **Two-level flow control** — `Http2FlowControl` tracks connection window and per-stream window independently; WINDOW_UPDATE is emitted when consumed bytes cross 50% of the initial window to avoid stalling senders
- **HttpRouter bridge** — Http2RequestAdapter constructs a standard `HttpRequest` from `:method`, `:path`, `:authority`, `:scheme` pseudo-headers and regular headers, routes it through the unchanged `HttpRouter`, then serializes the `HttpResponse` as HEADERS (with status) + DATA (body) + END_STREAM
- **Http2Feature + HttpFeatureCategory.HTTP2** — follows the same `HttpFeature` SPI used by all other http module features; adding `HttpFeatureCategory.HTTP2` to a feature set is sufficient to enable HTTP/2 on an existing HTTP/1.1 server

### Implementation Details

- **31 source files** across 9 packages (frame, hpack, stream, connection, server, client, feature, config, demo)
- Binary frame codec with length-prefix (24-bit), type byte, flags byte, and 31-bit stream identifier
- HPACK static table: 61 pre-defined header name/value pairs; dynamic table: eviction-on-overflow FIFO with byte-size tracking
- Huffman codec: 257-symbol code table (256 octets + EOS); encode via lookup table, decode via bit-trie
- Stream manager: tracks all streams by ID, enforces odd/even ID convention (client/server), detects stream ID reuse
- Connection preface: validates the 24-byte client magic (`PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n`) and initial SETTINGS exchange
- Http2Config: wraps Http2Settings + push policy + profile name
- Demo programs covering the five key usage scenarios: simple server, multiplexing, server push, H2c upgrade, flow control

### Test Coverage

- **168 tests** — all passing
- frame=27: encode/decode round-trips for all 10 frame types, flag combinations, error codes
- hpack=37: static table lookups, dynamic table add/eviction, Huffman encode/decode, header block encode/decode
- stream=41: state machine transitions (all valid and invalid paths), flow control arithmetic, concurrent stream limits, stream reset
- connection=26: preface validation, settings negotiation, PING/PONG, GOAWAY, settings acknowledgement
- server=16: end-to-end request/response, server push, H2c upgrade, concurrent requests
- demo=21: functional tests for SimpleHttp2Server, MultiplexingDemo, ServerPushDemo, H2cUpgradeDemo, FlowControlDemo

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count, incl. the per-package breakdown); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-19: Deterministic branch-coverage lift — 81.53% → 88.43%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom,
by DETERMINISTIC tests only — no new timing-dependent coverage, no E2E budget
changes.

**Zero-coverage classes (new test classes — the branch had no existing coverage)**

- `client/Http2ClientTest` (7 tests, new class) — `Http2Client` was a pure
  frame builder (connect / sendRequest → `List<Http2Frame>` / buildResponse)
  with no transport and no existing tests: settings negotiation surfaces
  through `Http2Config` (RFC 7540 `maxFrameSize` validated 16384..16777215 —
  the chunking test runs the legal minimum 16384 with a 40000-byte body →
  1 HEADERS + 3 DATA chunks, last with END_STREAM), hop-by-hop header
  filtering (Host → `:authority`; `connection`/`transfer-encoding` dropped),
  HPACK-decoded pseudo-headers, HALF_CLOSED_LOCAL stream state after a
  body-less GET, response reconstruction (pseudo-header filter, body
  accumulation), missing-`:status` rejection.
- `transport/InMemoryHttp2TransportTest#testHttp2PairCreateAndExchange` — the
  http2-specific `createPair()` (four direction-specific deques) had no
  existing test; send/receive round-trip on it.

**Result**: 230 tests (was 222), 0 failures; line coverage 81.53% → 88.43%
(1039/1175) on a single local run — deterministic, no variance surface.

README Tests badge: 222 → 230.

## 2026-12-25: h2c socket wiring — service branch + live interop vs caddy (task #31)

The module had no socket path: all 230 tests ran on the in-memory transport
and the service branch (the manager-driven datapath) had no h2 server/client
service — the HTTP/1.1 module got its service branch first, h2 never followed.

**Wire fixes**

- `:scheme` was hardcoded "https" → `Http2Config.scheme()` + `Http2Config.h2c()`:
  h2c MUST send "http" (RFC 9113 §8.1.2.3). The scheme is now honored in the
  client request frames and the server PUSH_PROMISE frames.
- `Http2FrameCodec.decode(ByteBuffer)` — streaming decode for the socket loop:
  TCP delivers arbitrary chunks, never frame-aligned units; an incomplete tail
  stays in the internal accumulator until the next feed. The batch
  `decodeFrames(ByteBuffer[])` now shares the splitter.
- `Http2Server.responseFrames(adapter, connection, stream, response)` — the
  HEADERS+DATA construction is a shared static: the in-memory server and the
  new channel handler build responses identically.
- `PipelineHttp2Transport(DataChannel, initialRingCapacity)` — the 8 KB ring
  start removes the 64 KB pre-allocation multiplied by the number of accepted
  connections (the DNS one-shot OOM shape, run 136373492986).

**The service branch (mirrors the HTTP/1.1 service branch)**

- `Http2ServerService` + `Http2ServerChannelHandler` — one
  `PipelineHttp2Transport` + `Http2Connection` per accepted channel, served by
  a long-lived per-connection vthread frame loop. The deliberate HTTP/2
  divergence from HTTP/1.1: the connection is PERSISTENT and multiplexed — the
  loop runs until EOF/service-stop, and a quiet read slice on a live
  multiplexed connection is normal (continue, don't break; the 90 s per-slice
  budget is a hang detector). The session is created idempotently
  (`computeIfAbsent`) from BOTH `onConnect` and the first `onRead` (WIP D-16:
  a fast client's preface can be read before `onConnect` — buffered, not
  dropped). Request dispatch when the stream reaches HALF_CLOSED_REMOTE
  (bodyless HEADERS-END_STREAM and body DATA-END_STREAM alike) with a
  per-session dispatched set. Teardown is the D-12 flush-before-close shape:
  GOAWAY (while the ring/queue is still open) → flush → close.
- `Http2ClientService` — ONE persistent connection established in
  `doConnect` (the full client preface — 24-byte magic + first SETTINGS —
  written there); `send()` writes the request frames and then reads + feeds
  ALL frames through `Http2Connection.processFrame` (auto SETTINGS-ACK /
  PING-ACK / WINDOW_UPDATE), returning on the active stream's END_STREAM;
  RST_STREAM on the active stream → IOException.

**In-module E2E** — `Http2ServiceBranchE2ETest` (8 tests, loopback manager
rig): GET/POST round trip, multiplexed reuse (3 sequential requests, the
server keeps exactly ONE live connection), a 64 KiB body spanning 4× the 16 KiB
max frame, the 500 handler-exception path, server-disconnect fail-fast
(two valid arms pinned — markEof → IOException vs the manager having closed
the socket → IllegalStateException; the dispatch timing decides which),
refused-port fail-fast (< 5 s).

**Result**: 238 tests (was 230), 0 failures. README Tests badge: 230 → 238.

**Interop** — `interop-tests/Http2InteropTest` (5 tests) against caddy:2
h2c in the `interop-web` group; full group 47/47 green. The GOAWAY-9
(compression error) mystery is closed: lego's hpack is RFC-compliant (verified
live both directions against Caddy) — the earlier failure came from a
hand-built probe with a wrong incremental new-name type byte (0x25 = a
dynamic-table-size update in that HPACK layout, not a new-name literal; the
correct byte is 0x40 — x/net v0.60.0 `encodeTypeByte` + RFC 7541 C.2.1 vector
+ a live Caddy 200). Details: `interop-tests/doc/plans/WIP.md` §8.27.

## 2026-12-30: Documentation audit (task #27, S2) — dropped the drifted Table of Contents from doc/REQUIREMENTS.md

The TOC blocks had drifted from the actual heading order (the root README's
carried the same defect and was fixed in the same arc); append-only history
and all commit entries are unchanged. S2 also removed the stale
`Total Tests` header lines from the same files' headers (the count lives in
the module README's Tests badge — the Documentation Scoping rule).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the http2 README's demo table names now link each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 9113 (HTTP/2) + RFC 7541 (HPACK) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
