# WAMP Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: June 16, 2026
- **Purpose**: WAMP protocol implementation with invariant core + WebSocket adapter

---

## WAMP Extension Points — SessionState, Meta Procedures, Call Timeout, Active Sessions (2026-08-13)

### Original Request
> "Implement 4 backward-compatible changes to lego-flow's WAMP to enable RWAMP extensions: SessionState enum in WampSession, registerMetaProcedure() in WampRouter, call timeout support in Dealer, getActiveSessions() accessor in Realm."

### Reformulated Requirements
1. **SessionState enum** — Replace boolean `established` field in `WampSession` with proper lifecycle enum (PENDING → ESTABLISHED → CLOSING → CLOSED), preserving backward-compatible `isEstablished()` method
2. **Meta procedure registration** — Add `registerMetaProcedure()` / `unregisterMetaProcedure()` in `WampRouter` for extensibility, enabling external code to add custom meta procedures
3. **Call timeout** — Add `setTimeoutExecutor()` in `Dealer` with automatic timeout enforcement when `timeout` option is present in Call options; integrates with existing cancellation
4. **Active sessions accessor** — Add `getActiveSessions()` read-only accessor in `Realm` for session iteration

### Final Design Decisions
- **SessionState** — Enum with `isActive()` helper; PENDING on construction, ESTABLISHED on `establish()`, CLOSED on `close()`
- **Meta procedures** — Stored in ConcurrentHashMap, checked after built-in procedures; built-in procedures always take precedence
- **Call timeout** — Only active when executor is configured; uses milliseconds internally; cancel and yield both cancel active timeouts
- **Progressive results** — Original progressive results handling preserved; timeout cancellation only on final (non-progressive) yield

### Implementation Details
- **New source files**: `SessionState.java` (enum, 4 values, isActive helper)
- **Modified source files**: `WampSession.java` (state enum, getState()), `WampRouter.java` (meta procedure registry), `Dealer.java` (timeout scheduling, cancelTimeout, timeoutCall), `Realm.java` (getActiveSessions())
- **Total source files changed**: 5 (1 new + 4 modified)

### Test Coverage
- **New test classes**: `SessionStateTest` (6), `MetaProcedureTest` (5), `CallTimeoutTest` (5), `RealmActiveSessionsTest` (5)
- **Total tests**: 264 passing (up from 113; +151 total, +21 from this change)
- **Coverage**: Session lifecycle transitions, meta procedure registration/unregistration, timeout firing, timeout cancellation via yield/cancel, invalid timeout values, active sessions snapshot

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~50000 |
| Agent tool calls | ~40 |
| Agent wall time | ~60 min |
| Files created/modified | 10 (5 source + 5 test) |
| Lines added/removed | +180 / -15 |
| Tests added | 21 (total: 264) |

---


## WebSocket Adapter Completion — Full Server, Demo, and Test Expansion (2026-06-16)

### Original Request
> "Update the documentation for the wamp module. New/updated adapter source files were added: WebSocketWampTransport (fully implements WampTransport over WebSocket frames with bidirectional wiring, onFrame consumer, injectFrame, tryReceive), WampWebSocketHandler (createUpgradeResponse with wamp.2.json subprotocol), WebSocketWampService (new: manages WAMP sessions over WebSocket, handles HELLO/WELCOME/GOODBYE lifecycle, routes through realm Broker/Dealer, virtual threads), WampWebSocketFilter (new: AbstractDataFilter<ByteBuffer> with ENCODE/DECODE modes for WAMP JSON in WebSocket frames). New demo files: WsRpcDemo, WsPubSubDemo, FullWampServerDemo. New tests: CallerCalleeTest (6), PublisherSubscriberTest (7), WampRouterTest (10), WebSocketWampTransportTest (9), WampWebSocketHandlerTest (9), WsRpcDemoTest (2), WsPubSubDemoTest (2), FullWampServerDemoTest (6), RpcErrorHandlingDemoTest (4). Total: 86 tests (up from 31)."

### Reformulated Requirements

1. **Full WebSocket Transport** — `WebSocketWampTransport` must fully implement `WampTransport` over WebSocket frames: bidirectional wiring, `onFrame` consumer hook, `injectFrame` for test injection, `tryReceive` for non-blocking polling
2. **WebSocket Upgrade Negotiation** — `WampWebSocketHandler` must emit `createUpgradeResponse` advertising the `wamp.2.json` subprotocol so compliant clients can complete the handshake
3. **Session Orchestration Service** — `WebSocketWampService` must manage the full WAMP session lifecycle (HELLO/WELCOME/GOODBYE) over WebSocket, route messages through the realm's Broker and Dealer, and use virtual threads for non-blocking I/O
4. **Frame-level Filter** — `WampWebSocketFilter` must extend `AbstractDataFilter<ByteBuffer>` with ENCODE and DECODE modes, translating between raw WebSocket frames and WAMP JSON messages
5. **WebSocket Demo Suite** — three end-to-end demo programs covering RPC over WebSocket (`WsRpcDemo`), Pub/Sub with two subscribers (`WsPubSubDemo`), and multi-realm concurrent RPC + Pub/Sub (`FullWampServerDemo`)
6. **Expanded Core Test Coverage** — dedicated test classes for Caller/Callee, Publisher/Subscriber, and WampRouter to raise coverage from 31 to 86 tests

### Final Design Decisions

- **`onFrame` consumer hook** — exposes raw incoming frames to the transport owner, keeping deserialization concerns in the adapter and removing any need for core changes
- **`injectFrame`** — allows tests to push synthetic frames into the transport without a real WebSocket connection, enabling deterministic unit tests at adapter boundary
- **`WebSocketWampService` with virtual threads** — each session's receive loop runs on a virtual thread, giving simple blocking I/O semantics with high concurrency at no extra framework cost
- **`WampWebSocketFilter` ENCODE/DECODE modes** — mirrors the filter pattern used in the websocket module; a single filter class handles both directions with mode selection at construction time
- **`wamp.2.json` subprotocol** — advertised during HTTP Upgrade; ensures only WAMP-aware clients connect; aligns with WAMP spec §2.1

### Implementation Details

- **New source files (adapter)**: `WebSocketWampService.java`, `WampWebSocketFilter.java`
- **Updated source files (adapter)**: `WebSocketWampTransport.java` (bidirectional wiring, onFrame, injectFrame, tryReceive), `WampWebSocketHandler.java` (createUpgradeResponse + wamp.2.json)
- **New demo files**: `WsRpcDemo.java`, `WsPubSubDemo.java`, `FullWampServerDemo.java` (under `demo/websocket/`)
- **Total source files**: ~27 (up from 21)

### Test Coverage

- **New test classes**: `CallerCalleeTest` (6), `PublisherSubscriberTest` (7), `WampRouterTest` (10), `WebSocketWampTransportTest` (9), `WampWebSocketHandlerTest` (9), `WsRpcDemoTest` (2), `WsPubSubDemoTest` (2), `FullWampServerDemoTest` (6), `RpcErrorHandlingDemoTest` (4)
- **Total tests**: 86 passing (up from 31; +55 new tests)
- **Coverage areas added**: WebSocket frame wiring, subprotocol negotiation, session lifecycle over real WebSocket, filter encode/decode, multi-realm concurrency, RPC error handling

---

## Commit: Demo Expansion — Remaining Demo Sources and Tests (2026-06-16)

### Original Request
> "Single commit adding remaining demo sources and tests across all 4 modules. WAMP: 3 new demo sources + 4 new tests, test count up from 86 to 113. Sources: MultiRealmDemo, CalculatorServiceDemo, ChatRoomDemo. Tests: MultiRealmDemoTest, CalculatorDemoTest, ChatRoomDemoTest, WsConnectionDemoTest."

### Reformulated Requirements

1. **`MultiRealmDemo`** — end-to-end demo creating two independent realms with overlapping topic/procedure names to demonstrate realm isolation; verifies that events and RPC calls in realm A do not leak to realm B
2. **`CalculatorServiceDemo`** — RPC-focused demo registering arithmetic procedures (add, subtract, multiply, divide) as Callee and invoking them as Caller; exercises argument passing, result handling, and divide-by-zero error propagation
3. **`ChatRoomDemo`** — Pub/Sub-focused demo simulating a multi-participant chat room with multiple subscribers on the same topic; demonstrates event fan-out and subscriber lifecycle (subscribe, receive, unsubscribe)
4. **`MultiRealmDemoTest`** (test) — verifies realm isolation: same topic/procedure names in different realms do not interfere
5. **`CalculatorDemoTest`** (test) — verifies all four arithmetic operations and error handling for division by zero
6. **`ChatRoomDemoTest`** (test) — verifies message fan-out to all subscribers and correct unsubscribe behaviour
7. **`WsConnectionDemoTest`** (test) — verifies WebSocket transport connection lifecycle (connect, HELLO/WELCOME handshake, GOODBYE teardown) using `injectFrame` / `tryReceive` hooks

### Final Design Decisions

- All three demo sources use `InMemoryTransport` to keep demos self-contained and runnable without a network stack
- `ChatRoomDemo` uses a `List<Subscriber>` to demonstrate explicit multi-subscriber fan-out; no new infrastructure required
- `CalculatorServiceDemo` registers error handling inline on the Callee side using standard WAMP ERROR message — no framework changes needed
- `WsConnectionDemoTest` targets the adapter layer; it exercises the full `WebSocketWampTransport` → `WebSocketWampService` → `WampRouter` stack using `injectFrame`/`tryReceive`, consistent with the established adapter test pattern

### Implementation Details

- **3 new demo source files**: `MultiRealmDemo.java`, `CalculatorServiceDemo.java`, `ChatRoomDemo.java` (under `demo/base/`)
- **4 new test files**: `MultiRealmDemoTest.java`, `CalculatorDemoTest.java`, `ChatRoomDemoTest.java` (under `demo/base/`), `WsConnectionDemoTest.java` (under `demo/websocket/`)
- No new production packages or adapter changes

### Test Coverage

- **New demo tests**: `MultiRealmDemoTest`, `CalculatorDemoTest`, `ChatRoomDemoTest`, `WsConnectionDemoTest`
- **Total: 113 WAMP tests (764 total project)**

---

## Initial Commit — WAMP Module Implementation (2026-06-16)

### Original Request
> "Implement WAMP protocol with invariant base + WebSocket adapter. Two-layer architecture: transport-agnostic core for pure WAMP logic, and a WebSocket adapter that bridges to HTTP WebSocket."

### Reformulated Requirements

1. **WAMP Message Types** — sealed interface hierarchy for all WAMP message types (HELLO, WELCOME, GOODBYE, PUBLISH, SUBSCRIBE, CALL, REGISTER, etc.)
2. **Session Lifecycle** — full session management with HELLO/WELCOME handshake and GOODBYE teardown
3. **RPC Roles** — Caller (invoke procedures) and Callee (register procedures) with the Dealer routing between them
4. **Pub/Sub Roles** — Publisher (emit events) and Subscriber (receive events) with the Broker routing between them
5. **Router** — combined Broker + Dealer component for centralized message routing
6. **Realms** — isolated routing domains; sessions belong to exactly one realm
7. **Transport SPI** — `WampTransport` interface abstracting send/receive, enabling multiple transport backends
8. **WebSocket Adapter** — production adapter implementing WampTransport over WebSocket frames
9. **Dual API** — sync + async, procedural + functional (consistent with service module convention)

### Final Design Decisions

- **Sealed interface for messages** — enables exhaustive pattern matching via `switch` expressions; compile-time safety for message handling
- **Transport-agnostic core** — core package has zero transport dependencies; all I/O goes through WampTransport SPI
- **WampTransport SPI** — simple send/receive contract allowing future adapters (raw TCP, long-polling) without core changes
- **InMemoryTransport for testing** — in-process transport that requires no HTTP server; enables fast, isolated core tests
- **Realm isolation** — sessions and subscriptions scoped to realms; prevents cross-realm message leakage

### Implementation Details

- **Source files**: 21 files across core and adapter packages
- **Core package** (`ssg.legoflow.wamp.core`): messages, sessions, roles (Caller, Callee, Publisher, Subscriber), router (Broker, Dealer, WampRouter), realms (Realm, RealmManager), transport SPI (WampTransport, InMemoryTransport)
- **Adapter package** (`ssg.legoflow.wamp.adapter.websocket`): WebSocketWampTransport, message serialization/deserialization
- **Dependencies**: blocks, service, http, web-services

### Test Coverage

- 31 tests passing
- Core tests use InMemoryTransport (no HTTP server required)
- Coverage areas: message creation, session lifecycle, RPC call/register, pub/sub publish/subscribe, router routing, realm isolation, transport SPI

---

## Commit: `TBD` - DemoWampAll Comprehensive Demo (2026-07-07)

### Original Request
> "Create DemoAll classes for messaging/wamp module following the pattern from messaging/mqtt. DemoWampAll.java in src/main/java demo/base package, DemoWampAllTest.java in src/test/java demo/base package. Cover all major features: RPC, pub/sub, realm isolation, session lifecycle, calculator service, chat room, serialization, prefix subscription."

### Reformulated Requirements
1. Create `DemoWampAll` with `USE_EXTERNAL` flag, `Results` record, `runAll()`, individual demo methods
2. Cover 8 features: RPC, pub/sub, realm isolation, session lifecycle, calculator service, chat room, serialization, prefix subscription
3. Reuse existing demos: SimpleRpcDemo, SimplePubSubDemo, MultiRealmDemo, CalculatorServiceDemo, ChatRoomDemo
4. Use InMemoryTransport pairs for session lifecycle and prefix subscription demos
5. Create `DemoWampAllTest` with AssertJ assertions on each Results field
6. Javadoc on all public classes/methods with @since 0.1.0

### Final Design Decisions
- Reuse existing demo classes (SimpleRpcDemo, SimplePubSubDemo, etc.) for proven patterns
- Session lifecycle demo manually creates HELLO/WELCOME/GOODBYE handshake through InMemoryTransport
- Prefix subscription demo uses Broker with `Map.of("match", "prefix")` option

### Implementation Details
- `messaging/wamp/src/main/java/ssg/legoflow/wamp/demo/base/DemoWampAll.java` — 8 demo methods covering all WAMP features
- `messaging/wamp/src/test/java/ssg/legoflow/wamp/demo/base/DemoWampAllTest.java` — single test verifying all Results fields

### Test Coverage
- 1 new test added (DemoWampAllTest.testAllFeatures)
- Total: 295 tests passing

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~50K |
| Agent tool calls | ~30 |
| Agent wall time | ~15 min |
| Files created/modified | 4 |
| Lines added/removed | +340 / -0 |
| Tests added | 1 (total: 295) |

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-19: Deterministic branch-coverage lift — 81.79% → 85.15%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom,
by DETERMINISTIC tests only — two new methods in the existing `WampSerializerTest`
(the module's uncovered lines were pure text-serializer/JSON-parser logic, not
E2E timing).

- `testSerializeDeserialize_remainingMessageArms` — round-trips for the five
  WAMP message types whose serialize AND deserialize switch arms were untested:
  Error, Unsubscribe, Unsubscribed, Unregister, Unregistered.
- `testJsonParser_valueArms` — the built-in JSON parser's value arms: every
  `parseString` escape arm (n/t/r/quote/backslash/slash + the unknown-escape
  default) via a hand-crafted Hello, the `parseNumber` decimal/exponent/
  signed-exponent arms, and the `parseBoolean`/`parseNull` arms — both via
  direct `deserialize` and via a serialize→deserialize round-trip with
  boolean/null/double details.
  Gotcha: `quote()` does NOT escape control characters (a raw `\n` is written
  verbatim and re-read verbatim, so round-trips survive) — hand-crafted inputs
  must use JSON escape sequences to reach the parser's escape arms; a Java
  `\/` is not a valid string escape (the JSON `\/` sequence is written
  `\\/` in Java source).

**Result**: 281 tests (was 279), 0 failures; line coverage 81.79% → 85.15%
(1468/1724) on a single local run — deterministic, no variance surface.

README Tests badge: 279 → 281.

## 2026-12-22: interops-ext — spec copies pinned in the module; WAMP RPC request-id semantics verified against the current draft

Triggered by the `WampInteropTest.testRpcCall` investigation (interop-tests,
branch interops-ext) and a user directive: keep a LOCAL copy of the spec(s)
used for the implementation in the PROTOCOL module, with the URL(s) of the
originals, so "what was implemented based on what" — and the diff between
the current spec and the implementation — can be recomputed later against a
pinned document.

### What was added
- `doc/specs/` — pinned copies of the WAMP 2.0 IETF draft sections the module
  implements: the full basic profile (`rfc/text/basic/*`: introduction,
  building_blocks, messages, publish_subscribe, remote_procedure_call,
  sessions, security_model, uri_reference) + `rfc/text/advanced/messages.md`
  (the extra messages CHALLENGE 4 / AUTHENTICATE 5 / CANCEL 49 / INTERRUPT 69
  with wire formats) + the `rfc/wamp.md` front matter. `doc/specs/README.md`
  carries the source URLs, the clone commit, and the spec-facts evidence
  anchors used in this investigation.
- Source: <https://github.com/wamp-proto/wamp-proto>, commit
  `6b39f053a6c05e19928cbe9cbf3f553dbe6615f5` (master, 2026-12-22; docName
  `draft-oberstet-hybi-crossbar-wamp-04`, date 2025-09-16). wamp-proto.org —
  the rendered-spec site — is fully down (404 on all paths, 2026-12-22); the
  GitHub repository is the canonical source.

### Spec facts confirmed for the RPC path (used by the interop fix)
- INVOCATION `Request`: "a sequential ID in the _session scope_, incremented
  by the Dealer and used to correlate the *Callee's* response with the
  request" (`basic/remote_procedure_call.md`) — the DEALER's own id, not the
  caller's CALL id. A router forwarding with a fresh INVOCATION id is
  spec-correct.
- Callee answers with YIELD (70): `[YIELD, INVOCATION.Request|id,
  Options|dict, YIELD.Arguments|list]`; the dealer maps it back and sends
  RESULT (50): `[RESULT, CALL.Request|id, Details|dict, YIELD.Arguments|list]`
  to the original caller.
- Verified consistent with the module's `WampMessageType` codes and `Dealer`
  (own `invocationIdCounter`, `pendingInvocations` keyed by it, `handleYield`
  replying with the CALL request id) — no implementation change needed.
  The bug was in the interop test (see interop-tests entry below).

### Status note
The message surface (codes 1–70, formats) matches the pinned draft.
`doc/COMPLIANCE.md` claims the advanced profile (CRA/ticket/cryptosign,
progressive results, shared registration, CANCEL/INTERRUPT, meta API); a
section-by-section diff audit of those advanced sections against
`doc/specs/` (fetching the remaining `rfc/text/advanced/*` files) is the
follow-up — the pinned copy is its baseline.

## 2026-12-25: Docs audit — specs/README current-state compliance

- `doc/specs/README.md` — removed the "fetched 2026-12-22" date (the pinned clone-commit hash remains the stable spec identifier) and the "as of 2026-12-22" wording in the wamp-proto.org-down note: current-state docs carry no dates and no "as of" (strict rule). The draft's own header date (2025-09-16) is a fact about the spec and stays.

## 2026-12-30: Documentation audit (task #27, S2) — dropped the drifted Table of Contents from doc/REQUIREMENTS.md

The TOC blocks had drifted from the actual heading order (the root README's
carried the same defect and was fixed in the same arc); append-only history
and all commit entries are unchanged. S2 also removed the stale
`Total Tests` header lines from the same files' headers (the count lives in
the module README's Tests badge — the Documentation Scoping rule).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the wamp README's demo tables now link each demo to its source file in the demos module (in-process + WebSocket) (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — doc/specs navigation links added (task #48)

doc/specs is pre-existing (wamp-proto, sha-pinned README); the README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md), the COMPLIANCE pointer was added (the README link line was the only missing piece).
