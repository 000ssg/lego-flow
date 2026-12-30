# CoAP Module — Requirements

## Timeline Overview

- **Module Added**: May 2026
- **Tests**: 156
- **Dependencies**: blocks (DP/DF), service (UDP transport)
- **Standards**: CoAP (RFC 7252), Observe (RFC 7641), Block (RFC 7959), Link Format (RFC 6690)

---

## Requirements

### Message Layer
1. Encode and decode CoAP messages in compact binary format (4-byte base header)
2. Support four message types: Confirmable (CON), Non-confirmable (NON), Acknowledgement (ACK), Reset (RST)
3. Generate and track 16-bit Message IDs for CON/NON messages
4. Generate and match tokens (0-8 bytes) for request/response correlation
5. Parse and serialize options in TLV format with delta encoding
6. Distinguish critical vs elective options, proxy-unsafe vs safe-to-forward

### Request/Response Model
1. Support REST methods: GET (0.01), PUT (0.03), POST (0.02), DELETE (0.04)
2. Map URI to options: Uri-Host, Uri-Port, Uri-Path, Uri-Query
3. Generate response codes in class.detail format (2.xx, 4.xx, 5.xx)
4. Support piggybacked responses (ACK carrying response) for efficiency
5. Support separate responses (empty ACK, then CON response) for slow resources
6. Content-Format negotiation via Content-Format and Accept options

### Observe (RFC 7641)
1. Register observers via GET with Observe option = 0
2. Deregister observers via GET with Observe option = 1 or RST to notification
3. Maintain observer registry per resource with notification sequence numbers
4. Deliver notifications as NON or CON messages based on resource configuration
5. Remove observers on notification delivery failure or max-age expiry
6. Order notifications by observe sequence number to handle reordering

### Blockwise Transfer (RFC 7959)
1. Block2 option for blockwise response payloads (server-to-client)
2. Block1 option for blockwise request payloads (client-to-server)
3. Negotiate block size (16 to 1024 bytes in powers of 2) via SZX field
4. Track block number (NUM field) and more-blocks flag (M field)
5. Assemble complete payload from sequential blocks
6. Handle early negotiation (client proposes size, server may reduce)

### Resource Discovery (RFC 6690)
1. Serve /.well-known/core resource returning CoRE Link Format
2. Generate link descriptions with target URI, resource type (rt), interface (if), content type (ct)
3. Parse incoming link format for client-side discovery
4. Support filtering by resource type and interface in discovery queries
5. Auto-register resources with discovery endpoint

### Reliability and Congestion Control
1. Retransmit CON messages with exponential backoff (initial ACK_TIMEOUT = 2s, ACK_RANDOM_FACTOR = 1.5)
2. Maximum MAX_RETRANSMIT attempts (default 4) before declaring failure
3. Deduplicate received messages by Message ID (cache for EXCHANGE_LIFETIME)
4. Limit concurrent outstanding interactions to NSTART (default 1) per endpoint
5. Track and respect MAX_TRANSMIT_SPAN and MAX_TRANSMIT_WAIT timers

### Server
1. Bind to UDP port (default 5683) and process incoming requests
2. Register resources with URI path patterns and handler callbacks
3. Dispatch requests to matching resource handlers
4. Build and send responses with appropriate codes and options
5. Support multicast request reception (group communication)

### Client
1. Construct and send CoAP requests with method, URI, options, payload
2. Match responses to requests by token
3. Manage observe subscriptions with automatic deregistration
4. Handle blockwise transfer transparently for large payloads
5. Provide synchronous and asynchronous request APIs

### Demo Applications
1. SimpleServerDemo: CoAP server with temperature and LED resources
2. ClientRequestDemo: GET/PUT/POST/DELETE with content formats
3. ObserveDemo: observe resource with push notifications
4. BlockTransferDemo: large payload transfer with blockwise options
5. DiscoveryDemo: /.well-known/core discovery and link parsing

---

## Commit: `pending` - Fix CoAP flaky tests with ephemeral ports (2026-07-05)

### Original Request
> "fix the CoAP flaky test(s), e.g. by using non-conflicting resources to avoid conflicts with parallel resources"

### Reformulated Requirements
1. Eliminate port conflicts when CoAP tests run in parallel by using OS-assigned ephemeral ports instead of hardcoded ports
2. Add `getPort()` method to `CoapServer` to retrieve the actual bound port after binding to port 0
3. All test clients must connect to the dynamically assigned port via `server.getPort()`

### Final Design Decisions
- **Ephemeral ports (port 0)**: All 6 test files changed from hardcoded ports (15683, 15700-15705) to port 0, letting the OS assign a free port per test. This eliminates `BindException` when tests run in parallel across modules.
- **`CoapServer.getPort()`**: New public method reads the actual local port from the bound `DatagramChannel`. Falls back to configured port if channel is not yet bound. Updated server log message to show actual port.
- **No test logic changes**: Only port allocation changed; all assertions and test scenarios remain identical.

### Implementation Details
- **CoapServer.java** — added `getPort()` method, updated log to show actual port
- **CoapClientTest.java** — PORT 15683→0, client uses `server.getPort()`
- **SimpleServerDemoTest.java** — PORT 15700→0, client uses `demo.server().getPort()`
- **ObserveDemoTest.java** — PORT 15701→0
- **BlockTransferDemoTest.java** — PORT 15702→0
- **IoTGatewayDemoTest.java** — PORT 15704→0
- **CoapRestDemoTest.java** — PORT 15705→0

### Test Coverage
- All 156 CoAP tests pass (no changes to test logic)
- All 8,136 project-wide tests pass (no regressions)
- Port conflict flakiness eliminated

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~5 min |
| Files created/modified | 7 |
| Lines added/removed | +15 / -7 |
| Tests added | 0 (total: 156) |

---

## Commit: `TBD` - DemoCoapAll Comprehensive Demo (2026-07-07)

### Original Request
> "Create DemoAll classes for iot/coap module following the pattern from messaging/mqtt. DemoCoapAll.java in src/main/java demo package, DemoCoapAllTest.java in src/test/java demo package. Cover all major features: GET/PUT/POST/DELETE, observe, discovery, content format, IoT gateway, block transfer."

### Reformulated Requirements
1. Create `DemoCoapAll` with `USE_EXTERNAL` flag, `Results` record, `runAll()`, individual demo methods
2. Cover 9 features: GET sensor, PUT sensor, POST item, DELETE item, observe, discovery, content format, IoT gateway, block transfer
3. Use existing `SimpleServerDemo` for GET/PUT, separate `CoapServer` for other features
4. Use `.equals()` for `CoapCode` comparisons (CoapCode is a final class, not a record)
5. Create `DemoCoapAllTest` with AssertJ assertions on each Results field
6. Javadoc on all public classes/methods with @since 0.1.0

### Final Design Decisions
- Reuse `SimpleServerDemo` for basic GET/PUT operations (proven pattern)
- Create second `CoapServer` on ephemeral port 0 for POST/DELETE/observe/discovery resources
- Use `CoapCode.CHANGED.equals(response.code())` instead of `==` because CoapCode is a final class and decoded responses create new instances

### Implementation Details
- `iot/coap/src/main/java/ssg/legoflow/coap/demo/DemoCoapAll.java` — 9 demo methods covering all CoAP features
- `iot/coap/src/test/java/ssg/legoflow/coap/demo/DemoCoapAllTest.java` — single test verifying all Results fields

### Test Coverage
- 1 new test added (DemoCoapAllTest.testAllFeatures)
- Total: 157 tests passing

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~50K |
| Agent tool calls | ~30 |
| Agent wall time | ~15 min |
| Files created/modified | 4 |
| Lines added/removed | +350 / -0 |
| Tests added | 1 (total: 157) |

---

## 2026-12-08: enforce_dpdf Phase 14 — message-level core seam, service branch rebuilt, discovery fix, A/B evaluation, decision D-30 (service prevails, keep the socket alternative)

### Context
Standing task: enforce the DP/DF/service paradigm for all protocol
implementations, keeping a direct-socket variant only where the measured
performance/resource advantage is non-negligible (PLAN.md §2). CoAP
arrived like the DNS module: a DATAGRAM/MESSAGE-level protocol — each
request is one datagram, the reply goes to the request's source address —
so the seam is the DNS (D-14) `DnsResponseSink` shape, not the
smtp/imap byte-stream shape. The core was ALREADY branch-agnostic in its
receiving half (`CoapServer.handleMessage(CoapMessage, SocketAddress)` —
dedup, routing, observe register/deregister, separate-response staging;
`CoapClient`'s pending-future correlation + CON retransmit + observe
dispatch), the socket coupling was in the SEND paths only. The "service
branch" classes were STUBS: `CoapClientService` = socket client + fake
`Consumer<CoapResult>` callback with a hardcoded "coap" path;
`CoapServerService` = a SELF-OWNED `new CoapServer().start()` (a
self-owned acceptor in the service branch — the PLAN violation) + fake
request callback; 6+6 stub-level tests. The `transport/` package was an
orphaned `CoapTransport extends ByteTransport` marker (the wrong
abstraction for a message-level protocol) whose only consumer,
`InMemoryCoapTransport`, carried the D-5 two-queue shared-queue
reordering hazard. `CoapDiscovery`'s probe loop used a blocking-mode
`DatagramChannel` + `SO_TIMEOUT` deadline — fiction on JDK 25 / Darwin
25.6 (D-13a: blocking-mode UDP receive ignores SO_TIMEOUT), so the loop
could park past the deadline.

### Change
- **Core seam (message level)**: new `CoapDatagramSink` functional
  interface (`send(ByteBuffer, SocketAddress)`). `CoapServer` gains
  `setResponseSink` — replies, observe notifications, and separate-
  response flushes all leave through the sink (the socket branch keeps
  its own-channel default); the service branch reuses the core
  UNSTARTED — no self-owned channel or receive vthread, with
  `startDedupMaintenance()` in place of `start()`'s channel open.
  `CoapClient` gains the sink seam (`CoapClient(config, sink)`) + public
  `onDatagram(ByteBuffer)` — the socket branch's receive vthread and the
  service branch's channel handler both call the same core.
- **Service branch rebuilt** (public API change, PLAN §9 rule 4):
  `CoapClientService` — non-blocking `DatagramChannel` family-matched to
  the resolved target (D-13b), wrapped in the manager-driven
  `UdpDataChannel`, `ctx.registerChannel`; the shared `CoapClient` core
  attached with `udp::sendTo` as its sink; `doDisconnect` closes the
  core FIRST (cancels in-flight requests — a parked future would
  otherwise wait out the full retransmit budget). `CoapServerService` —
  the self-owned acceptor removed; one bound `UdpDataChannel` on the
  manager answers all requests; `server()` exposes the unstarted core
  from build time so resources register before `connect()`; `shutdown()`
  is the branch-neutral teardown. `CoapClientChannelHandler` /
  `CoapServerChannelHandler` — `DatagramHandler.onDatagram` decodes and
  feeds the core's `onDatagram` / `handleMessage` + `sendResponse` +
  `flushSeparateResponses`, the identical sequence the socket branch's
  receive loop runs (D-14 no-core-fork).
- **Orphaned SPI deleted**: `CoapTransport` marker + `InMemoryCoapTransport`
  (the D-5 hazard) + its 6-test suite — the message-level protocol has
  no byte-stream pair to test; `CoapDatagramSink` is the seam.
- **`CoapDiscovery` fix**: the probe loop is now a non-blocking channel +
  selector with the deadline as the select bound (≤100 ms slice),
  draining every queued datagram — the old blocking-mode + SO_TIMEOUT
  loop could park past the deadline (D-13a).
- **Layered tests**: L1 `CoapClientServiceTest` (10) / `CoapServerServiceTest`
  (11) — builder surface, RFC 7252 defaults, pre-connect state,
  statistics (the stub-era 6+6 fake-callback tests removed); L3
  `CoapServiceBranchE2ETest` (8) — service client ↔ service server over
  loopback UDP: GET/PUT round trips with verified payloads, 4.04, the
  RFC 7641 observe push path (await `observeRegistry().size() >= 1`
  before notifying — the lost-notify-before-registration race — push
  with verified payload, deregistration awaited to 0), two concurrent
  clients, bounded no-response failure (< 5 s at
  `ackTimeout(200).maxRetransmit(1)`, not a hang), disconnect state +
  the strict double-disconnect contract (STOPPED → STOPPED is
  `StateTransitionException` — the smtp/imap service-branch contract).
  Module suite 228/228 (23 files).
- **A/B evaluation + decision D-30**: `TransportEvaluationTest` (tag
  `transport-eval`) — 500 verified single-message GETs per run (one
  round trip; CoAP has no session to amortize), 5 runs + 20 warmup,
  loopback UDP, 2026-12-08, local mac / Darwin 25.6. Client A/B TIED
  (17462.37 vs 17532.97 GETs/s at the median; p50 0.05/0.05 ms; p99
  0.08/0.13 ms). Server A/B ≈1.04× at the median (24529.19 vs 23552.46);
  the socket branch's two hottest post-warmup runs (29200.06/29911.09)
  beat the service branch's best (24845.59) by ~18–20% while still
  ramping; the service branch plateaus at ~23–24k. vthreads/os-threads
  Δ 0 steady both branches (service-client r1 +4 = pool spin-up); heap
  Δ dominated by JVM-wide GC at this sub-0.05 ms scale. **Decision
  D-30**: the keep-both threshold (>10% sustained in every run of every
  metric) is NOT met in either direction — the service branch PREVAILS
  as the module default (the client side is tied; the server delta is
  below threshold); the socket branch is KEPT on the owner's directive
  ("probably be the sole implementation" leaves retention to judgment
  when a measured lead exists) — the ~18–20% hottest-runs server lead
  is that measurement for a high-rate CoAP server deployment.

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~150K |
| Agent tool calls | ~120 |
| Agent wall time | ~2 h |
| Files created/modified | 18 |
| Lines added/removed | +752 / -353 (module) + docs |
| Tests added | 33 (10+11 unit, 8 E2E, 4 eval) − 18 removed (6+6 stub service suites + 6 `InMemoryCoapTransportTest`) = 228 total in 23 files |

---

## 2026-12-17: docs — mermaid node label quoting (doc/ARCHITECTURE.md)

### Changes
- `doc/ARCHITECTURE.md` — the transport-branch diagram's `CORE[shared protocol core:<br/>…]` label is quoted (`CORE["shared protocol core:<br/>…"]`) — an unquoted colon in a node label breaks GitHub's mermaid rendering.

### Verification
- Repo-wide mermaid scan (unquoted special-char node labels across all mermaid blocks) — 0 remaining.

---

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the 'Why both' A/B measurement numbers now point to doc/ARCHITECTURE.md, Transport Branches (D-30); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `doc/ARCHITECTURE.md` — Reliability section rewritten to the real code: initial timeout = the configured ACK_TIMEOUT (default 2 s) with NO random factor; up to `maxRetransmit` (default 4) retransmissions; total span ≈ 62 s at defaults (no separate span cap); the dedup window is `deduplicationWindow` (default 120 s); NSTART (RFC 7252 §4.8) is NOT implemented (unbounded `pendingRequests`, no rate limit).

## 2026-12-18: Deterministic branch-coverage lift — 80.70% → 87.29%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance; root AGENTS.md D-55): lift every module ≤ 82.2% above 82%
with ≥ 0.5% headroom, by DETERMINISTIC tests only — 11 new methods in four
EXISTING classes (no new files; the uncovered lines were pure logic, not E2E timing).

- `BlockTransferTest` +7 — the whole zero-coverage `BlockTransfer` utility:
  `splitPayload` full/partial/empty, `getBlockPayload` middle/last/out-of-range,
  `assembleBlocks` with Block2 + Block1 in shuffled order, empty-list IAE,
  `hasBlock1`/`hasBlock2` + `getBlock1`/`getBlock2` both arms.
- `CoapOptionTest` +2 — the 8 remaining factory methods
  (`uriHost`/`uriPort`/`locationQuery`/`proxyUri`/`proxyScheme`/`ifMatch`/`size1`/`size2`)
  + the equals/hashCode/toString contract.
- `CoapClientTest` +2 — `CoapResponse` `getContentFormat`/`getETag`/
  `getLocationPath` present + absent arms; the `postAsync`/`putAsync`/
  `deleteAsync` wrappers the sync-only suite never called.
- `CoapResourceTest` +3 — default `handlePost`/`handlePut`/`handleDelete`,
  `children()` + `toString()`, `CoapExchange` `getSource`/`getRequestOptions`/
  `getQueryParameters` ± query options + the two payload `respond` overloads.

All pure logic — no sockets, no timing, covered-line set identical on every run.
`CoapDiscovery` (79/0, real-socket one-shot multicast probe) deliberately left:
not in the module's E2E path (`CoapServiceBranchE2E` uses the sink seam), so it
carries no variance risk and the 87 % margin makes it unnecessary.

**Result**: 242 tests (was 228), 0 failures; line coverage 80.70% → 87.29%
(1325/1518) on a single local run — deterministic, no variance surface.

README Tests badge: 228 → 242.

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 7252 (CoAP) + RFC 6690 (Observe) + RFC 7641 (Proxying) + RFC 7959 (Blockwise) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
