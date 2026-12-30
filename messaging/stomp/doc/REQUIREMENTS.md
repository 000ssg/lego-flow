# STOMP Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 258
- **Dependencies**: blocks (DP/DF), service (lifecycle), http (WebSocket adapter, optional)
- **Standards**: STOMP 1.2 (stomp.github.io), backward compatible with 1.0 and 1.1

---

## Requirements

### Frame Codec
1. Parse and serialize all 16 STOMP frame types (11 client + 4 server + heartbeat)
2. Handle text-based wire format: COMMAND\n, headers, blank line, body, NULL terminator
3. Implement header value escaping per STOMP 1.2: `\n` (newline), `\\` (backslash), `\c` (colon), `\r` (carriage return)
4. Support binary body via `content-length` header (NULL bytes allowed in body)
5. Detect and handle heart-beat frames (empty EOL)
6. Skip leading EOLs between frames (inter-frame whitespace)
7. First occurrence of repeated headers wins (STOMP 1.2 spec)
8. Support both LF and CR+LF line endings

### Headers
1. Case-sensitive header names (per STOMP 1.2 spec)
2. Preserve header insertion order (LinkedHashMap)
3. Standard header constants for all protocol headers (host, accept-version, destination, id, ack, etc.)
4. Support put, putIfAbsent, get, getOrDefault, contains, remove operations

### Session Management
1. Lifecycle states: CONNECTING -> CONNECTED -> DISCONNECTING -> DISCONNECTED
2. Track subscriptions per session (subscription ID -> destination)
3. Track active transactions per session
4. Track pending receipts per session
5. Generate unique message IDs per session (sessionId + counter)
6. Store heart-beat intervals (client and server, send and receive)
7. Thread-safe: ConcurrentHashMap for subscriptions, ConcurrentHashSet for transactions/receipts, AtomicLong for message IDs

### Broker
1. Accept connections via StompTransport SPI (transport-agnostic)
2. Perform version negotiation: support 1.0, 1.1, 1.2; prefer highest mutual version
3. Handle CONNECT/STOMP with login/passcode credentials
4. Route messages from SEND to matching SUBSCRIBE destinations (fan-out)
5. Support three acknowledgment modes: auto, client (cumulative), client-individual
6. Implement transactions: BEGIN creates buffer, SEND/ACK/NACK buffered, COMMIT applies all, ABORT discards all
7. Send RECEIPT frames when `receipt` header is present on any client frame
8. Send ERROR frames for protocol violations with descriptive messages
9. Heart-beat negotiation in CONNECT/CONNECTED exchange
10. Session cleanup on disconnect: remove subscriptions, transactions, pending acks
11. Handle graceful disconnect (DISCONNECT + RECEIPT) and ungraceful (connection loss)
12. Virtual thread per connection for concurrent handling

### Client
1. Connect to broker with configurable host, login, passcode, heart-beat settings
2. Version negotiation: send accept-version 1.0,1.1,1.2
3. Send messages to destinations with optional content-type and content-length
4. Send messages within transactions
5. Send with receipt: return CompletableFuture that completes on RECEIPT
6. Subscribe to destinations with configurable ack mode (auto, client, client-individual)
7. Unsubscribe by subscription ID
8. ACK and NACK (standalone and within transactions)
9. Transaction management: begin, commit, abort
10. Graceful disconnect with receipt confirmation
11. Background receiver thread (virtual thread) dispatching MESSAGE, RECEIPT, ERROR
12. Error handler registration for ERROR frames
13. Heart-beat monitoring with send/receive tracking

### Transport SPI
1. Define StompTransport interface: send(frame), receive(), close(), isOpen()
2. Blocking receive semantics
3. Transport responsible for frame boundary detection

### TCP Adapter
1. TcpStompTransport: raw TCP socket with NULL-byte frame boundary detection
2. Byte-by-byte reading with content-length awareness for binary bodies
3. Heart-beat detection (all-newline data)
4. Synchronized send on output stream
5. TcpStompServer: ServerSocket accept loop on virtual thread, auto-port support (port 0)
6. TcpStompClient: convenience wrapper creating Socket + TcpStompTransport + StompClient

### WebSocket Adapter
1. WebSocketStompTransport: one STOMP frame per WebSocket text message
2. String-based codec (encodeToString / decodeFromString)
3. Incoming frame queue (LinkedBlockingQueue) for blocking receive
4. Non-blocking tryReceive() variant
5. WebSocketStompHandler: HTTP upgrade handler, subprotocol `v12.stomp`

### Heart-Beat
1. Parse heart-beat header value: `cx,cy` (send capability ms, receive desire ms)
2. Format heart-beat header value
3. Negotiate intervals: send = MAX(client-cx, server-cy), receive = MAX(server-cx, client-cy); 0 if either is 0
4. Track last send/receive timestamps
5. shouldSendHeartbeat(): true if elapsed time exceeds send interval
6. isReceiveTimedOut(): true if elapsed time exceeds 2x receive interval (tolerance margin)

### Demo Applications
1. SimplePubSubDemo: broker + publisher + subscriber, message delivery verification
2. RequestReplyDemo: request-reply pattern over two destinations
3. TransactionalDemo: BEGIN/SEND/COMMIT and BEGIN/SEND/ABORT flows
4. InMemoryStompTransport: blocking queue pairs for testing without network I/O

---

## 2026-12-14: WebSocket adapter — first tests (16), 3 transport bugs + 1 broker event-contract gap fixed; coverage 81.6 % → 85.1 %

### Context

CI coverage gate (run 133079686417) reported the stomp module at 79.8 %,
below the uniform 80 % floor. The uncovered lines were dominated by the
`adapter.websocket` package (`WebSocketStompTransport` /
`WebSocketStompHandler`, 50 lines at 0 %) — never tested since the module
was written. Writing the first tests for the adapter exposed three real
bugs in `WebSocketStompTransport` and one gap in the broker's event
contract.

### Change

- **`WebSocketStompTransport`** — three receive-path bugs:
  - The read path called `flip()` on a buffer that was already wrapped at
    position 0 / limit N — `flip()` zeroed the remaining count, so every
    `receiveWithTimeout` returned 0 bytes and the adapter could never
    deliver a frame. Removed (a fresh `wrap()` chunk and a stashed tail
    are both positioned to read).
  - Short reads dropped the tail of a chunk that did not fit the caller's
    buffer — bytes were lost and frame order corrupted. Added a `pending`
    tail: the undelivered suffix is served before the queue on the next
    read (a stashed tail is positioned at its head, so the read re-slices
    it to position 0 before use).
  - `close()` (and the remote-close callback) never woke a reader parked
    in `incomingQueue.poll(...)` — it blocked until its timeout even
    though the transport was closed. Now a CAS-guarded zero-length EOF
    sentinel is offered on close (mirroring the in-memory pair's
    data-then-EOF contract: buffered data is drained first, then EOF).
- **`StompBroker`** — `SESSION_DISCONNECTED` fired only on the graceful
  DISCONNECT-frame path; an abrupt disconnect (EOF — network drop, client
  crash, hard close) removed the session from the broker's maps with no
  event, so monitoring never saw a dropped connection. The event now
  fires in `cleanupSession` — exactly once per session, on every cleanup
  path (graceful, abrupt, broker shutdown) — guarded by the
  `sessions.remove` return so a connection-thread/shutdown race cannot
  fire it twice. Removed the now-duplicate fire in `handleDisconnect`
  (the client still receives its RECEIPT before the cleanup closes the
  transport — ordering preserved).
- **`WebSocketStompTransportTest`** (new, 16 tests) — transport state and
  send (text-frame emission, sink-less drop, closed-throw), receive
  (round-trip incl. multi-byte UTF-8, multi-frame order, timeout ≠ EOF,
  short-read tail in order, buffered-data-before-EOF, close wakes a
  parked reader, remote close frame closes and wakes, interrupt flag
  restored), handler (session→broker binding, `v12.stomp` subprotocol),
  and an end-to-end client + broker exchange over the WebSocket adapter
  with a loopback frame network (the client's connect handshake as a
  text frame; the RFC 6455 close handshake via the session's frame
  sender; broker `SESSION_DISCONNECTED` on the hard close).

### Verification

- `:lego-flow-stomp` suite: 258 tests, 0 failures (was 242).
- Local LINE coverage (CI-mode, `CI=true … -PenableCoverage=true`):
  81.63 % (1222/1497) before → 85.12 % (1287/1512) after; the
  `adapter.websocket` classes go from 0 % to fully covered.
- The E2E test fails without the broker event fix (`SESSION_DISCONNECTED`
  never fires on a hard close) — the test pins the contract.

---

## 2026-12-15: D-16 accept-path race — idempotent per-channel transport creation (opt_2 WIP O2-11)

### Background
The manager's accept path is not ordered with the first read (enforce_dpdf WIP D-16): the accepted channel is registered and the selector woken **before** `fireConnect` runs, so a fast client's first bytes can be dispatched as `onRead` before `onConnect` creates the per-channel transport. The dns one-shot TC→TCP path hit exactly this in the opt_2 Phase 3 full-suite regression (opt_2 WIP O2-11) and dropped the bytes on the null map lookup; `StompServerChannelHandler` carried the same `get()` + drop shape.

### Changes
- **`StompServerChannelHandler`** — the per-channel `PipelineTransport` is created through `transportByChannel.computeIfAbsent(channel, PipelineTransport::new)` from **both** `onConnect` and `onRead`: whichever event wins the race, the transport exists exactly once and the early read is buffered, not dropped.

### Verification
- `./gradlew :lego-flow-stomp:test --rerun` — 258 tests, 0 failures. D-16 battery: dns 520 / ssh 940 / amqp 446 / stomp 258 / kafka 1321 / mqtt 363 — 0 failures.

See doc/plans/opt_2/WIP.md (O2-11) and service `doc/ARCHITECTURE.md` § "Accept Path Contract (D-16)".

---

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — badge sync

- `README.md` — the missing Tests badge added (258).

## 2026-12-19: Deterministic branch-coverage lift — 82.0% → 86.63%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom,
by DETERMINISTIC tests only — six new methods across the two codec test classes
(the module's uncovered lines were pure codec/stream logic, not E2E timing).

- `core/StompCodecTest` +4 — `testDecodeRangeValidation` (the null-data and
  invalid-range validation arms of `decode(byte[], offset, length, strictNull)`),
  `testFindFrameEndArms` (every error arm of the public
  `findFrameEnd(byte[], strictNull)`: frame-incomplete on empty data, the
  EOL-only frame-end at index 2, the EOL-then-full-frame boundary, the
  unknown-command rejection, the CRLF header arm, the escaped-colon −1 arm of
  `findUnescapedColon`, no-newline/missing-header-terminator/unterminated-line
  arms, invalid content-length, body-shorter-than-content-length, the
  content-length boundary, and the strict missing-NULL vs non-strict
  whole-buffer arms), `testDecodeStrictNullBodyArms` (strict
  `Missing NULL terminator` vs non-strict whole-rest body; a bare EOL decodes
  as HEARTBEAT even in strict mode), `testUnescapeHeaderValueArms` (`\c` → `:`,
  `\\` → `\`, `\n`/`\r`, unknown escapes left as-is, plain/null pass-through).
- `codec/StompCodecTest` +2 — `testDecodeCrlfHeaders` (the CRLF header-terminator
  fallback arm of the legacy `StompCodec.decode`) and `testDecodeCommandOnly`
  (the no-header-section branch: command = trimmed text, empty body).
  Gotchas (all test-side): the CRLF fallback slices at `headerEnd + 2`, which
  keeps the SECOND CRLF of the `\r\n\r\n` separator as a body prefix (pinned as
  `"\r\nbody"`, production left as-is); and the STOMP 1.2 colon escape is `\c`
  — `\:b` is an unknown escape and passes through unchanged.

**Result**: 264 tests (was 258), 0 failures; line coverage 82.0% → 86.63%
(1309/1511) on a single local run — deterministic, no variance surface.

Also noted (production, untested by design): the legacy `codec/StompCodec`
buffer-pool helpers `getBufferFromPool`/`returnBufferToPool` are DEAD CODE —
`encode` inlines the pool logic and never calls them. Flagged as deletion
candidates for a future cleanup commit (no behavior change expected).

README Tests badge: 258 → 264.

## 2026-12-30: Source-comment audit (task #46) — the legacy `codec` package is marked as legacy, not production

`codec/StompCodec` (the message-level pooled-buffer codec over
`StompMessage`) is used ONLY by the buffer-pooling benchmark — the transports
use `core.StompCodec` (frame-level `StompFrame`, STOMP 1.2 header escaping,
`StompFrameCodec` reassembly). The class javadoc now says so explicitly and
names the production path; the "simplified implementation — in practice would
need to handle frame boundaries" inline comment (which read as a production
gap) is replaced with the actual scope statement. AGENTS.md's stale
"service pipeline" claims for `StompMessage`/`codec` corrected. No behavior
change.

## 2026-12-30: doc/specs pin — reference spec pinned locally (task #48)

doc/specs: STOMP 1.2 specification (stomp-specification-1.2.html, stomp.github.io) local copy. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
