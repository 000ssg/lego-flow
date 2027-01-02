
# Lego Flow AMQP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-446-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.3.0-SNAPSHOT-blue.svg)]()

AMQP 1.0 protocol module for the Lego Flow framework, providing container (server) and client implementations for advanced message queuing.

## Overview

This module implements AMQP 1.0 (ISO 19464 / OASIS), enabling Java applications to build message containers and clients for enterprise messaging. The architecture is transport-agnostic, layering protocol handling on top of the framework's service and blocks abstractions:

```mermaid
graph TD
    API["Client / Container API"]
    Sess["Session Multiplexing"]
    Link["Link Layer (credit-based flow)"]
    Deliv["Delivery Management"]
    Perf["Performative Codec (9 types)"]
    Types["Type System Codec (22 types)"]
    Frame["Frame Codec"]
    Trans["Transport SPI"]
    Svc["service module"]

    API --> Sess --> Link --> Deliv --> Perf --> Types --> Frame --> Trans --> Svc
```

- **Service layer**: `AmqpClientService` and `AmqpContainerService` wire the protocol stack through `SelectableChannelManager` (server) or virtual threads (client)

## Features

- **AMQP 1.0 (ISO 19464)** -- full protocol stack from type system to connection management
- **Container (server)** -- accepts connections, manages sessions/links, routes messages by address
- **Client** -- connect, create sessions, attach sender/receiver links, send/receive messages
- **9 performatives** -- Open, Begin, Attach, Flow, Transfer, Disposition, Detach, End, Close
- **Credit-based flow control** -- link-level credit grants, session-level incoming/outgoing windows
- **Delivery semantics** -- at-most-once (pre-settled), at-least-once (settled on accept)
- **6 delivery states** -- Received, Accepted, Rejected, Released, Modified, TransactionalState
- **Complete type system** -- 22 AMQP primitive types + list, map, array, described types
- **SASL authentication** -- ANONYMOUS, PLAIN, EXTERNAL mechanisms with pluggable authenticator
- **Message model** -- all 7 sections: header, delivery/message annotations, properties, application properties, body (data/value/sequence), footer
- **Transport-agnostic core** -- ByteTransport SPI with pipeline (TCP) and in-memory implementations
- **Virtual threads** -- container uses virtual thread executor for high-concurrency connection handling

## Quick Start

### Start a container

The container core is headless — it opens no sockets. It serves connections through
`handleConnection(ByteTransport)`; for real TCP the service layer (`AmqpContainerService`)
drives a `PipelineTransport` over the `SelectableChannelManager`.

```java
var config = ContainerConfig.defaults();
var container = new AmqpContainer(config);
container.start();
```

### Connect a client and send a message

The client takes the same seam — wire a fresh in-memory pair to the container, build the
client on the other end:

```java
var pair = InMemoryTransport.createPair();
container.handleConnection(pair[0]);

var config = ClientConfig.builder()
    .containerId("my-app")
    .build();
try (var client = new AmqpClient(config)) {
    client.connect(pair[1]);
    AmqpSession session = client.createSession();
    SenderLink sender = client.createSender(session, "sender-1", "my-queue");

    client.send(sender, AmqpMessage.of("Hello AMQP!"), true);
}
```

### Receive messages

```java
var pair = InMemoryTransport.createPair();
container.handleConnection(pair[0]);

try (var client = new AmqpClient(config)) {
    client.connect(pair[1]);
    AmqpSession session = client.createSession();
    ReceiverLink receiver = client.createReceiver(session, "receiver-1", "my-queue");

    Delivery delivery = receiver.receive(5, TimeUnit.SECONDS);
    System.out.println("Received: " + delivery.message().bodyAsString());
    receiver.accept(delivery.deliveryId());
}
```

### Request/reply with message properties

```java
var request = new AmqpMessage()
    .properties(Properties.builder()
        .messageId("req-1")
        .correlationId(UUID.randomUUID().toString())
        .replyTo("reply-queue")
        .build())
    .bodyString("What is the answer?");

client.send(requestSender, request, true);
```

### SASL PLAIN authentication

```java
var config = ClientConfig.builder()
    .host("localhost").port(5672)
    .saslMechanism(new PlainMechanism("user", "password"))
    .build();
```

## Package Structure

```
- ssg.legoflow.messaging.amqp/
    - client/ — Client: connect, session, sender/receiver links, SASL, BrokerMode
    - client/service/ — AmqpClientService + channel handler (TCP service wrapper)
    - container/ — Container (server): headless connection handling, route, session/link management
    - server/service/ — AmqpContainerService + channel handler (TCP service wrapper)
    - common/ — Constants, error conditions, connection state, exceptions, event listener
    - delivery/ — Delivery tracking, delivery states (sealed), codec
    - link/ — Sender and receiver links with credit-based flow control
    - message/ — Message model (7 sections), message codec, header, properties
    - sasl/ — SASL mechanisms (ANONYMOUS, PLAIN, EXTERNAL), authenticator
    - session/ — Session multiplexing, flow control windows, link registry
    - transport/ — Frame codec, performative codec, AmqpFrame, InMemoryTransport + PipelineTransport
    - types/ — AMQP type system (22 types), binary codec, descriptors
```

## Demo Applications

The demo applications live in the top-level `demos` module (`ssg.legoflow.messaging.amqp.demo`):

1. **[SimpleSendReceiveDemo](../../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/SimpleSendReceiveDemo.java)** -- Container + producer + consumer, basic message flow
2. **[PubSubDemo](../../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/PubSubDemo.java)** -- One publisher, multiple subscribers on the same address
3. **[RequestReplyDemo](../../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/RequestReplyDemo.java)** -- Request/reply pattern using correlation-id and reply-to properties
4. **[TransactionDemo](../../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/TransactionDemo.java)** -- Transactional delivery states (commit/rollback)
5. **[DemoAmqpAll](../../demos/src/main/java/ssg/legoflow/messaging/amqp/demo/DemoAmqpAll.java)** -- All-in-one scenario

## Dependencies

This module depends on:
- `lego-flow-blocks` -- DP/DF data processing primitives
- `lego-flow-service` -- TCP transport, lifecycle management, virtual threads

---

**Part of the [Lego Flow](../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../README.md) | [Root Architecture](doc/ARCHITECTURE.md)
