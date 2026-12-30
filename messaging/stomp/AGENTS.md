# messaging / stomp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `stomp` module implements STOMP 1.2 (Simple Text Oriented Messaging Protocol) for text-based publish/subscribe messaging. It provides both broker and client implementations with a transport-agnostic invariant core (`ByteTransport` SPI) and pluggable transports: in-memory, pipeline TCP (service layer), and WebSocket.

## Key Interfaces

- `StompBroker` -- message broker: destination routing, subscription management, transactions, ack modes, receipts, optional auth/ACL
- `StompBrokerConfig` -- broker configuration: supported versions, heart-beats, authenticator, ACL checker, persistence adapter, queue size limits
- `StompClient` -- client: connect, send, subscribe, ack/nack, transactions, receipts, heart-beats
- `StompCodec` -- text-based frame parser/serializer with header escaping per STOMP 1.2 spec
- `StompFrameCodec` -- frame stream reassembly over a `ByteTransport` (bounded `receiveBy(deadline)` for handshakes, unbounded `receive()` for session loops)
- `StompFrame` -- immutable frame record (command, headers, body)
- `StompMessage` -- legacy application message type (message-level `codec` + benchmarks; NOT the transport path, which uses `StompFrame`)
- `InMemoryTransport` / `PipelineTransport` / `WebSocketStompTransport` -- `ByteTransport` implementations (in-memory pairs, DataChannel pipeline for TCP, WebSocket text frames)
- `StompSession` -- session lifecycle (CONNECTING/CONNECTED/DISCONNECTING/DISCONNECTED)
- `StompTransaction` -- transaction buffer for BEGIN/COMMIT/ABORT with buffered SEND/ACK/NACK
- `HeartbeatMonitor` -- heart-beat negotiation and monitoring

## Package Breakdown

| Package | Purpose |
|---------|---------|
| (top level) | `StompMessage` -- legacy message type (used by `codec` + benchmarks) |
| `core` | Transport-agnostic STOMP protocol: commands, frames, frame codec, headers, session, broker, broker config, client, transactions, heart-beats, event listener |
| `codec` | legacy message-level `StompCodec` (pooled buffer; benchmark surface) — the production frame codec is `core.StompCodec` |
| `transport` | `InMemoryTransport` + `PipelineTransport` (`ByteTransport` implementations), `StompFrameCodec` (frame stream reassembly) |
| `client/service` | `StompClientService` + `StompClientChannelHandler` (TCP service layer) |
| `server/service` | `StompServerService` + `StompServerChannelHandler` (TCP service layer) |
| `adapter.websocket` | WebSocket transport: `WebSocketStompTransport` (text frames), `WebSocketStompHandler` (HTTP upgrade, subprotocol `v12.stomp`) |

Demo applications (pub/sub, request-reply, transactional, all-in-one) live in the top-level `demos` module, not in this module.

## STOMP-Specific Coding Conventions

### Commands (16 total: 11 client + 4 server + 1 heartbeat)
- Client: STOMP, CONNECT, SEND, SUBSCRIBE, UNSUBSCRIBE, ACK, NACK, BEGIN, COMMIT, ABORT, DISCONNECT
- Server: CONNECTED, MESSAGE, RECEIPT, ERROR
- Special: HEARTBEAT (empty EOL frame, not a real command per spec)

### Frame Wire Format
```
COMMAND\n
header1:value1\n
header2:value2\n
\n
body\0
```

### Header Escaping (STOMP 1.2)
- `\n` -- newline
- `\\` -- backslash
- `\c` -- colon
- `\r` -- carriage return
- First occurrence of a repeated header wins (per spec)

### Acknowledgment Modes
- **auto** -- messages acknowledged as soon as sent to subscriber (default)
- **client** -- cumulative ACK: acknowledging message N acknowledges all up to N
- **client-individual** -- per-message ACK: each message must be acknowledged individually

### Transaction Flow
- BEGIN(tx-id) -- start transaction, buffering begins
- SEND/ACK/NACK within transaction -- frames buffered, not applied
- COMMIT(tx-id) -- all buffered frames applied atomically
- ABORT(tx-id) -- all buffered frames discarded

### Heart-Beat Negotiation
- Header format: `cx,cy` (send capability ms, receive desire ms; 0 = disabled)
- Negotiated send = MAX(client-cx, server-cy) if both non-zero, else 0
- Negotiated receive = MAX(server-cx, client-cy) if both non-zero, else 0
- Receive timeout tolerance: 2x the negotiated interval

### Version Negotiation
- Client sends `accept-version:1.0,1.1,1.2`
- Server picks highest mutually supported version
- Prefers 1.2 > 1.1 > 1.0

## Transport SPI Pattern

The module follows the **invariant core + transport** pattern. All protocol logic lives in `core/` and is transport-agnostic. Transports are `ByteTransport` implementations; `StompFrameCodec` handles frame-boundary reassembly (NULL-byte termination) over the byte stream:
- `InMemoryTransport` -- in-memory pairs for testing (no I/O)
- `PipelineTransport` -- DataChannel pipeline; TCP is owned by the service layer (`StompServerService` / `StompClientService`)
- `WebSocketStompTransport` -- WebSocket text frames, one STOMP frame per WebSocket message

## Testing Practices

- All non-TCP tests use in-memory transport pairs (`InMemoryTransport`, no network I/O)
- `StompEventListener` — fires at `SESSION_CONNECTED`, `SESSION_DISCONNECTED`, `MESSAGE_DELIVERED`, `TRANSACTION_COMMITTED`, `TRANSACTION_ABORTED`. Use `StompEventListener.latchOnFirst(EventType)` for single-connection tests, `latchOnConnection(latch, event, sessionId)` when the ID is known, or `latchOnConnections(latchMap, event)` for multi-connection tests with a map of IDs. (See [doc/AGENTS_protocol_accuracy.md](../../doc/AGENTS_protocol_accuracy.md) §11 for full pattern.)
- Codec tests: encode/decode round-trips for all 16 commands, header escaping, binary body
- Broker tests: pub/sub, ack modes (auto/client/client-individual), transactions, receipts, version negotiation
- Client tests: connect, subscribe, send, transactions, disconnect
- Connect handshake is bounded: `StompClient.connect` fails within the
  handshake budget (default 30 s, `StompClient.DEFAULT_CONNECT_TIMEOUT_MS`)
  on a silent or dead broker instead of blocking forever —
  `StompFrameCodec.receiveBy(deadline)` for bounded receives, unbounded
  `receive()` for session loops where broker silence is normal. The broker
  closes the connection transport on every handler exit path so a peer
  observes EOF promptly.
- Service-layer tests: `StompClientService` / `StompServerService` + channel handlers, `PipelineTransport` stream reassembly
- WebSocket adapter tests: `WebSocketStompTransportTest` drives the pure
  `WebSocketSession` state machine (no sockets) — frames in via
  `handleFrame` / `injectFrame`, frames out via `onFrame` / `setFrameSender`;
  the end-to-end test wires two sessions as a loopback network against a
  real `StompBroker` (the RFC 6455 close handshake travels the session's
  frame sender)

> **General test patterns**: See [../../doc/AGENTS_test_patterns.md](../../doc/AGENTS_test_patterns.md)
> **Protocol accuracy rules**: See [../../doc/AGENTS_protocol_accuracy.md](../../doc/AGENTS_protocol_accuracy.md)
