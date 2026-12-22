# messaging / wamp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Overview

The **wamp** module implements the WAMP (Web Application Messaging Protocol) with a two-layer architecture:
- **Invariant core** — transport-agnostic pure WAMP logic (messages, sessions, roles, router, realms)
- **WebSocket adapter** — bridges the core to HTTP WebSocket transport

This separation allows the WAMP protocol logic to remain independent of any specific transport, enabling future adapters (raw TCP, long-polling) without modifying core code.

**Spec baseline**: the module is implemented against the WAMP 2.0 IETF draft (wamp-proto, docName `draft-oberstet-hybi-crossbar-wamp-04`). Pinned local copies of the spec sections used (basic profile + advanced message definitions) live in `doc/specs/` with source URLs and clone commit in `doc/specs/README.md` — consult them before changing message formats or request/response correlation, and diff new spec versions against the pinned copy before adopting changes.

## Key Interfaces

### WampMessage (sealed)
Sealed interface for all WAMP message types (HELLO, WELCOME, GOODBYE, PUBLISH, SUBSCRIBE, CALL, REGISTER, etc.). Pattern matching via `switch` expressions.

### WampSession
Represents a client session within a realm. Manages session lifecycle and message routing.

### WampRouter (Broker + Dealer)
Central routing component combining:
- **Broker** — routes pub/sub messages between publishers and subscribers
- **Dealer** — routes RPC calls between callers and callees

### WampTransport (SPI)
Transport-agnostic interface for send/receive operations. Allows plugging in different transport mechanisms.

### Roles
- **Caller** — initiates RPC calls
- **Callee** — registers and handles RPC procedures
- **Publisher** — publishes events to topics
- **Subscriber** — subscribes to topics and receives events

### Realm & RealmManager
Realms provide isolated routing domains. RealmManager handles realm creation and session assignment.

## Package Structure

### Core — `ssg.legoflow.wamp.core`
Pure WAMP logic with no transport dependency:
- Messages, sessions, roles, router, realms
- `transport/` — WampTransport SPI definition

Demo applications (in-process and WebSocket) live in the top-level `demos` module (`ssg.legoflow.wamp.demo`), not in this module. The in-process `InMemoryTransport` is test-scope (`src/test`), with a copy in the `demos` module.

### Adapter — `ssg.legoflow.wamp.adapter.websocket`
Bridges WAMP core to HTTP WebSocket:
- `WebSocketWampTransport` — fully implements `WampTransport` over WebSocket frames; bidirectional wiring, `onFrame` consumer hook, `injectFrame` (test injection), `tryReceive` (non-blocking poll)
- `WampWebSocketHandler` — HTTP Upgrade handler; `createUpgradeResponse` advertises `wamp.2.json` subprotocol
- `WebSocketWampService` — manages WAMP sessions over WebSocket; drives HELLO/WELCOME/GOODBYE lifecycle, routes through realm Broker/Dealer, uses virtual threads per session
- `WampWebSocketFilter` — `AbstractDataFilter<ByteBuffer>` with ENCODE and DECODE modes for WAMP JSON in WebSocket frames

## WampTransport SPI

The `WampTransport` interface defines the contract for send/receive operations. To add a new transport:
1. Implement `WampTransport`
2. Handle message serialization for the transport
3. Wire into WampRouter

Current implementations:
- `WebSocketWampTransport` — production WebSocket adapter (bidirectional wiring, onFrame, injectFrame, tryReceive)
- `InMemoryTransport` — in-process transport for testing (test-scope; a copy lives in the `demos` module)

## Dependencies
- blocks (core DP/DF framework)
- service (service lifecycle, dual API)
- http (HTTP protocol)
- web-services (web service components)

## Dual API Convention

- **Sync procedural** — direct method calls for session operations, RPC, pub/sub
- **Async wrapper** — `CompletableFuture<T>` return types via virtual threads
- **Functional style** — lambda-friendly registration and subscription

## Testing

- **Framework**: JUnit 5, AssertJ
- **Core tests**: use `InMemoryTransport` (test-scope) — no HTTP/WebSocket server needed
- **Adapter tests**: use `injectFrame` / `tryReceive` on `WebSocketWampTransport` for deterministic unit tests without a live server
- **Demo tests**: live in the `demos` module and exercise end-to-end flows (in-process and WebSocket)
