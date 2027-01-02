# Lego Flow STOMP -- Simple Text Oriented Messaging Protocol

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-264-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.3.0--SNAPSHOT-blue.svg)]()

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

The suite (current count in the Tests badge) covers:
- StompCodec: parse/serialize all commands, header escaping, binary body, round-trips
- StompFrameCodec: frame send/receive over transport, stream reassembly (batched/split frames, heartbeat, timeout, close)
- StompHeaders: put/get, case sensitivity, standard constants
- StompFrame: construction, text body, heartbeat
- StompCommand: client vs server, parsing
- StompSession: lifecycle, subscriptions, transactions, receipts
- StompTransaction: buffer, commit, abort, error handling
- StompEventListener: event firing, latch factories
- HeartbeatMonitor: parsing, negotiation, timer management
- StompBroker: pub/sub, ack modes, transactions, receipts, error handling
- StompAuth / StompAcl: login/passcode validation, destination ACL checks
- StompPersistence: persistence adapter round-trips
- StompSelector: message selector filtering
- StompClient: connect, subscribe, transactions, disconnect
- StompMessage + message codec: application message type and codec
- InMemoryTransport / PipelineTransport: transport pairs, stream reassembly
- Service layer: client/server channel handlers and services

## Documentation

- [COMPLIANCE.md](doc/COMPLIANCE.md) -- STOMP 1.2 protocol compliance matrix
- [REQUIREMENTS.md](doc/REQUIREMENTS.md) -- requirements and design decisions
- [ARCHITECTURE.md](doc/ARCHITECTURE.md) -- architectural decisions
- [specs/README.md](doc/specs/README.md) -- pinned reference specification (local copy of the STOMP 1.2 specification)
