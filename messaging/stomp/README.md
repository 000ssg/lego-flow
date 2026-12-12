# Lego Flow STOMP -- Simple Text Oriented Messaging Protocol

A complete STOMP 1.2 implementation with transport-agnostic invariant core, service-layer TCP support, and WebSocket adapter. Provides both broker and client implementations.

## Architecture

The module follows the **invariant core + adapter** pattern (same as the WAMP module):

```
- ssg.legoflow.messaging.stomp/
    - StompMessage.java — application message type
    - core/ — Transport-agnostic STOMP protocol
    - StompCommand.java — Enum of all 16 commands (client + server + heartbeat)
    - StompFrame.java — Immutable frame record (command, headers, body)
    - StompCodec.java — Frame parser/serializer with header escaping
    - StompHeaders.java — Case-sensitive header map with standard constants
    - StompSession.java — Session lifecycle (CONNECTING/CONNECTED/DISCONNECTING/DISCONNECTED)
    - StompBroker.java — Message broker: routing, subscriptions, transactions, receipts, auth/ACL
    - StompBrokerConfig.java — Broker config (authenticator, ACL checker, persistence, queue limits)
    - StompClient.java — Client: connect, send, subscribe, ack/nack, transactions
    - StompTransaction.java — Transaction buffer (SEND/ACK/NACK held until COMMIT/ABORT)
    - HeartbeatMonitor.java — Heart-beat negotiation and monitoring
    - StompProtocolException.java — Protocol violation exceptions
    - StompEventListener.java — protocol event listener (latchOnFirst/latchOnConnection)
    - codec/
        - StompCodec.java — StompMessage codec for the service pipeline
    - transport/
        - InMemoryTransport.java — in-memory ByteTransport pairs for testing
        - PipelineTransport.java — ByteTransport over a DataChannel (TCP)
        - StompFrameCodec.java — frame stream reassembly over a ByteTransport
    - client/service/ — StompClientService + channel handler (TCP service layer)
    - server/service/ — StompServerService + channel handler (TCP service layer)
    - adapter/websocket/
        - WebSocketStompTransport.java — ByteTransport over WebSocket text frames
        - WebSocketStompHandler.java — HTTP upgrade handler for STOMP-over-WebSocket
```

Demo applications (`SimplePubSubDemo`, `RequestReplyDemo`, `TransactionalDemo`, `DemoStompAll`)
live in the top-level `demos` module.

## Quick Start

### In-Memory Pub/Sub (No Network)

```java
var broker = new StompBroker();

// Create in-memory transport pairs
var pubPair = InMemoryTransport.createPair();
var subPair = InMemoryTransport.createPair();

// Connect transports to broker
broker.accept(pubPair[1]);
broker.accept(subPair[1]);

// Create and connect clients
var publisher = new StompClient(pubPair[0]);
var subscriber = new StompClient(subPair[0]);
publisher.connect("localhost");
subscriber.connect("localhost");

// Subscribe
subscriber.subscribe("/topic/news", msg -> {
    System.out.println("Received: " + msg.bodyAsText());
});

// Publish
publisher.send("/topic/news", "Breaking news!", "text/plain");
```

### TCP Client-Server (service layer)

The broker core is headless — for real TCP the service layer (`StompServerService` /
`StompClientService`) drives a `PipelineTransport` over the `SelectableChannelManager`.

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx);
ctx.setAttribute("channelManager", manager);
manager.startEventLoop();

var server = StompServerService.builder("localhost", 61613).build();
server.connect(ctx);   // broker core now serves real TCP connections

var clientService = StompClientService.builder("localhost", 61613).build();
clientService.connect(ctx);
clientService.getClient().subscribe("/queue/work", msg -> {
    System.out.println("Task: " + msg.bodyAsText());
});
```

### Transactional Messaging

```java
client.begin("tx-1");
client.send("/queue/orders", "order-1", "text/plain", "tx-1");
client.send("/queue/orders", "order-2", "text/plain", "tx-1");
client.commit("tx-1");  // Both messages delivered atomically
// Or: client.abort("tx-1");  // Both messages discarded
```

### Acknowledgment Modes

```java
// Auto (default) -- no ACK needed
client.subscribe("/topic/auto", "auto", handler);

// Client -- cumulative ACK
client.subscribe("/topic/cumulative", "client", msg -> {
    // ACK this message and all previous
    client.ack(msg.header(StompHeaders.ACK));
});

// Client-individual -- per-message ACK
client.subscribe("/topic/individual", "client-individual", msg -> {
    // ACK only this specific message
    client.ack(msg.header(StompHeaders.ACK));
});
```

## Features

- **STOMP 1.2 compliant** -- full protocol implementation per [stomp.github.io](https://stomp.github.io/)
- **Transport-agnostic core** -- protocol logic independent of transport layer (`ByteTransport` SPI)
- **TCP via service layer** -- `StompServerService` / `StompClientService` over `PipelineTransport`
- **WebSocket adapter** -- STOMP-over-WebSocket (subprotocol `v12.stomp`)
- **Broker** -- destination routing, subscription management, ack modes, transactions, receipts, optional auth/ACL, persistence, queue size limits
- **Client** -- connect, send, subscribe, ack/nack, transactions, receipts, heart-beats
- **Heart-beats** -- bidirectional negotiation and monitoring
- **Transactions** -- BEGIN/COMMIT/ABORT with buffered SEND/ACK/NACK
- **Three ack modes** -- auto, client (cumulative), client-individual
- **Header escaping** -- \n, \\, \c (colon), \r per STOMP 1.2 spec
- **Binary body support** -- content-length header enables NULL bytes in body
- **Version negotiation** -- supports 1.0, 1.1, 1.2; prefers highest
- **Virtual threads** -- connections handled on virtual threads (JDK 25)

## Dependencies

- `lego-flow-blocks` -- core DP/DF framework
- `lego-flow-service` -- service lifecycle
- `lego-flow-http` -- WebSocket adapter
- `lego-flow-acl` -- destination ACL checking
- SLF4J -- logging

## Test Coverage

**242 tests** covering:
- StompCodec (43 tests): parse/serialize all commands, header escaping, binary body, round-trips
- StompFrameCodec (18 tests): frame send/receive over transport, stream reassembly (batched/split frames, heartbeat, timeout, close)
- StompHeaders (14 tests): put/get, case sensitivity, standard constants
- StompFrame (10 tests): construction, text body, heartbeat
- StompCommand (5 tests): client vs server, parsing
- StompSession (10 tests): lifecycle, subscriptions, transactions, receipts
- StompTransaction (9 tests): buffer, commit, abort, error handling
- StompEventListener (10 tests): event firing, latch factories
- HeartbeatMonitor (17 tests): parsing, negotiation, timer management
- StompBroker (20 tests): pub/sub, ack modes, transactions, receipts, error handling
- StompAuth (5) / StompAcl (5): login/passcode validation, destination ACL checks
- StompPersistence (5 tests): persistence adapter round-trips
- StompSelector (6 tests): message selector filtering
- StompClient (14 tests): connect, subscribe, transactions, disconnect
- StompMessage + message codec (15 tests): application message type and codec
- InMemoryTransport (8) / PipelineTransport (8): transport pairs, stream reassembly
- Service layer (23 tests): client/server channel handlers and services

## Documentation

- [COMPLIANCE.md](doc/COMPLIANCE.md) -- STOMP 1.2 protocol compliance matrix
- [REQUIREMENTS.md](doc/REQUIREMENTS.md) -- requirements and design decisions
- [ARCHITECTURE.md](doc/ARCHITECTURE.md) -- architectural decisions
