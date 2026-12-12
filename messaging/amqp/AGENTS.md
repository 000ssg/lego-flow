# messaging / amqp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `amqp` module implements AMQP 1.0 (ISO 19464 / OASIS) messaging protocol. It provides both container (server) and client implementations, built on the `service` module for TCP transport and `blocks` for data processing primitives. The architecture is transport-agnostic: an invariant core handles all protocol logic through the `ByteTransport` SPI, with pipeline and in-memory adapters.

## Key Interfaces

- `AmqpContainer` -- container (server) with connection handling, session management, link routing, SASL auth
- `AmqpClient` -- client with connect, create session, attach sender/receiver links, send/receive messages
- `InMemoryTransport` / `PipelineTransport` -- `ByteTransport` implementations: in-memory pairs for tests, DataChannel pipeline for TCP
- `AmqpSession` -- session multiplexing with flow control windows (incoming/outgoing)
- `SenderLink` -- credit-based sender with delivery tracking
- `ReceiverLink` -- credit-based receiver with blocking/timed receive, message handler callback
- `Performative` -- sealed interface for all 9 transport performatives (Open, Begin, Attach, Flow, Transfer, Disposition, Detach, End, Close)
- `AmqpType` -- sealed interface for the complete AMQP type system (22 types)
- `DeliveryState` -- sealed interface for delivery outcomes (Accepted, Rejected, Released, Modified, Received, TransactionalState)

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `client` | Client implementation: connect, session creation, sender/receiver link attachment, SASL negotiation, `BrokerMode` (per-broker adaptations), synchronous single-reader frame I/O |
| `client/service` | `AmqpClientService` + `AmqpClientChannelHandler` (TCP service layer) |
| `container` | Container (server) implementation: headless connection handling via `handleConnection(ByteTransport)`, protocol header exchange, SASL negotiation, session/link/transfer handling, address-based message routing |
| `server/service` | `AmqpContainerService` + `AmqpContainerChannelHandler` (TCP service layer) |
| `common` | Shared constants (ports, frame sizes, protocol headers), error conditions (26 standard errors), connection state machine, exception type, event listener |
| `delivery` | Delivery tracking (delivery-id, tag, settlement future), delivery state sealed hierarchy (6 states), delivery state codec |
| `link` | Sender and receiver link implementations with credit-based flow control, delivery tracking, attach/detach lifecycle |
| `message` | AMQP message model (7 sections: header, delivery-annotations, message-annotations, properties, application-properties, body, footer), message codec |
| `sasl` | SASL authentication: SaslMechanism SPI, 3 mechanisms (ANONYMOUS, PLAIN, EXTERNAL), server-side authenticator with credential store and custom auth function |
| `session` | Session multiplexing: incoming/outgoing windows, transfer-id allocation, link management by handle, frame sender callback |
| `transport` | Frame codec, performative codec (9 performatives), AmqpFrame record, `InMemoryTransport` + `PipelineTransport` (`ByteTransport` implementations) |
| `types` | Complete AMQP type system (22 types as sealed records), self-describing binary codec with compact encoding, descriptor constants for all performatives/sections/states |

Demo applications (simple send/receive, pub/sub, request/reply, transactions) live in the top-level `demos` module, not in this module.

## AMQP-Specific Coding Conventions

### Performatives (all 9)
- OPEN (0x10), BEGIN (0x11), ATTACH (0x12), FLOW (0x13), TRANSFER (0x14)
- DISPOSITION (0x15), DETACH (0x16), END (0x17), CLOSE (0x18)

### Delivery Semantics
- **At-most-once**: sender pre-settles (settled=true in transfer), no acknowledgement
- **At-least-once**: sender sends unsettled, receiver sends disposition(accepted, settled=true) via `ReceiverLink.accept()`
- Exactly-once (dual-settlement exchange) is not implemented — `ReceiverLink.settle()` always sends settled=true and the sender applies remote dispositions without responding

### Credit-Based Flow Control
- Receiver issues credit to sender via flow performative
- Sender can only transfer when linkCredit > 0
- Auto-replenish: receiver re-issues credit when remaining drops below 25% of default (100)
- Session-level: incoming/outgoing windows track transfer-ids (default 2048)

### Connection State Machine
```
START -> HDR_SENT/HDR_RCVD -> HDR_EXCH -> OPEN_PIPE/OPEN_SENT/OPEN_RCVD -> OPENED
  -> CLOSE_PIPE/CLOSE_SENT/CLOSE_RCVD -> END
```

### SASL Negotiation
- SASL header exchange occurs before AMQP header exchange
- Container sends mechanisms list, client sends init with chosen mechanism + response
- Container sends outcome (0=ok, 1=auth, 2=sys, 3=sys-perm, 4=sys-temp)

### Type System Encoding
- Self-describing: each value prefixed with constructor byte (type code)
- Compact forms: uint0 (0x43), ulong0 (0x44), smalluint (0x52), smallulong (0x53), smallint (0x54), smalllong (0x55)
- Described types: 0x00 + descriptor + described-value (used for all performatives and message sections)
- Null trailing fields trimmed from performative field lists

## Transport-Agnostic Architecture

The invariant AMQP core communicates through the `ByteTransport` interface (`send(ByteBuffer)`, `receiveWithTimeout(ByteBuffer, long, TimeUnit)`, `close()`, `isOpen()`). Two implementations exist:

- **PipelineTransport**: DataChannel pipeline for production TCP connections (driven by the service layer)
- **InMemoryTransport**: creates linked pairs via `createPair()` for testing without TCP

The container's `handleConnection(ByteTransport)` method is public, allowing direct connection injection for testing.

## Testing Practices

- Unit tests for type codec: encode -> decode round-trip for all 22 primitive types plus composite types
- Type codec large forms (`TypeCodecLargeFormsTest`): >255-byte string/symbol/binary large constructors, list/map/array large forms (0xD0/0xD1/0xF0 with uint32 size+count), array shared-constructor round-trip for every element type (exercises `encodeValueOnly` + `constructorByteFor` + `decodeArrayElement` at once), composite array elements (encodable; array decode throws `AmqpException` — documented limitation), hand-crafted decode branches (0x56 BOOLEAN value byte, LIST_SMALL count 0, unsupported array element constructor), `toLong`/`toBoolean` rejection paths
- Frame codec tests: frame encode/decode, heartbeat frames, extended headers
- Frame codec stream (`AmqpFrameCodecImplStreamTest`): outbound `encode(Object)` wire layout (size/doff/type/channel/performative/payload), non-frame rejection, lifecycle callbacks (`onWrite` no-op, `onConnect`/`onError` accumulator reset), extractor exception path (swallowed, stops processing), accumulator bounds (empty put no-op, >16 MB growth throws)
- Performative codec tests: all 9 performatives encode/decode round-trip
- Message codec tests: all 7 message sections, body types (data, amqp-value, amqp-sequence)
- Session tests: flow control windows, transfer-id allocation, link management
- Link tests: credit-based flow, delivery tracking, settle/accept/reject/release
- Transport tests: InMemoryTransport pair connectivity
- Descriptor tests: all descriptor constants match spec values
- All tests use InMemoryTransport or loopback TCP (no external broker required)
- Test count: 446 (28 files)

### Codec correctness notes (found by the large-forms suites)

- **`AmqpType.Binary` equality** — the record default compared the `byte[]`
  by reference: a value decoded from the wire never equaled an equivalent
  locally-built value, and `Binary` keys in `AmqpMap` could not resolve by
  content. Fixed with content-based `equals`/`hashCode` (`Arrays.equals` /
  `Arrays.hashCode`).
- **`AmqpFrameCodecImpl.encode` double flip** — `TypeCodec.encode` returns a
  flipped (readable) buffer; the second `flip()` left `remaining()==0`, so
  the performative body was silently dropped from the encoded frame. The
  redundant flip is removed; the stream test pins the full wire layout.

### AMQP-Specific Testing

**`AmqpEventListener`** — fires at `CONNECTION_STARTED`, `CONNECTION_OPENED`, `SESSION_CREATED`, `LINK_ATTACHED`. Use `AmqpEventListener.latchOnFirst(EventType)` for single-connection tests, `latchOnConnection(latch, event, connectionId)` when the ID is known, or `latchOnConnections(latchMap, event)` for multi-connection tests with a map of IDs. (See [doc/AGENTS_protocol_accuracy.md](../../doc/AGENTS_protocol_accuracy.md) §11 for full pattern.)

**In-memory transport** — `InMemoryTransport.createPair()` creates two linked transports. Use `AmqpContainer.handleConnection(transport)` to inject the server side. For in-process tests requiring two threads, run the server on a **platform thread** (`Thread.ofPlatform().start()`) to avoid carrier thread starvation on CI. (See [doc/AGENTS_test_patterns.md](../../doc/AGENTS_test_patterns.md) §8-9.)

**Load-flake protection in service integration tests** — `AmqpServiceIntegrationTest` retry loops must catch `Exception | AssertionError` (a failed latch assertion is an `Error`, so a `catch (Exception)` loop never retried a flaky assertion and failed the test on the first flaky attempt), and the `*Internal` methods must clean up server/clients in `try/finally` (a leaked server from a failed attempt pollutes the next retry). Client `.timeout(...)` must match the server-side latch budget (30 s) so a slow-but-alive handshake is not killed client-side while the server is still counting it.

**Buffer clearing** — AMQP frame handlers reuse `ByteBuffer` instances. Always call `clear()` after reading before reusing the buffer for the next `readFully()` call. (See [doc/AGENTS_protocol_accuracy.md](../../doc/AGENTS_protocol_accuracy.md) §10.)

> **General test patterns**: See [../doc/AGENTS_test_patterns.md](../../doc/AGENTS_test_patterns.md)
> **Protocol accuracy rules**: See [../doc/AGENTS_protocol_accuracy.md](../../doc/AGENTS_protocol_accuracy.md)

### AMQP Service Integration Tests

The `AmqpServiceIntegrationTest` (TCP-based client ↔ container) exercises the full pipeline: `SocketChannel → SelectableChannelManager → DataChannel → ChannelPipeline → PipelineTransport → AMQP protocol layer`.

**Critical pattern**: Always set the `AmqpEventListener` on the server **before** calling `client.connect()`. The `CONNECTION_OPENED` event fires during the handshake, and if the listener is not yet registered, the event is missed and the test times out.

```java
// ✅ CORRECT: listener before connect
CountDownLatch openLatch = new CountDownLatch(1);
server.setListener(AmqpEventListener.latchOnFirst(openLatch, AmqpEventListener.EventType.CONNECTION_OPENED));
var client = AmqpClientService.builder("localhost", port).timeout(Duration.ofSeconds(10)).build();
client.connect(ctx);
assertThat(openLatch.await(10, TimeUnit.SECONDS)).isTrue();

// ❌ BROKEN: connect before listener — event missed
var client = AmqpClientService.builder("localhost", port).timeout(Duration.ofSeconds(10)).build();
client.connect(ctx);
server.setListener(AmqpEventListener.latchOnFirst(openLatch, ...)); // TOO LATE
```
