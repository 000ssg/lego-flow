
# Lego Flow WAMP — Web Application Messaging Protocol

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-281-brightgreen.svg)]()

WAMP protocol implementation with a two-layer architecture: transport-agnostic invariant core and pluggable WebSocket adapter.

## Features

### Basic Profile
- **RPC** — Caller/Callee roles with procedure registration and invocation
- **Pub/Sub** — Publisher/Subscriber roles with topic-based event routing
- **Router** — Combined Broker (pub/sub) + Dealer (RPC) message routing
- **Realms** — Isolated routing domains with session management
- **Session Management** — Full WAMP session lifecycle (HELLO/WELCOME/GOODBYE)
- **WebSocket Adapter** — Subprotocol negotiation (`wamp.2.json`, `wamp.2.msgpack`, `wamp.2.cbor`), bidirectional frame wiring, ENCODE/DECODE filter, virtual-thread session service
- **Transport SPI** — Pluggable transport layer for future adapters (raw TCP, long-polling)
- **Dual API** — Sync + async, procedural + functional

### Binary Serialization (from scratch, no external libraries)
- **MessagePack** — Full MessagePack spec: fixint, uint/int 8-64, fixstr/str8-32, bin8-32, fixarray/array16-32, fixmap/map16-32, nil, bool, float32/64
- **CBOR** — RFC 8949 encoding: major types 0-7, nested structures, half/single/double precision floats

### Advanced Profile
- **Pattern-based subscriptions** — Prefix matching and wildcard matching with `match` option
- **Progressive call results** — Streaming RPC results with `progress: true`
- **Call cancellation** — CANCEL/INTERRUPT messages with skip, kill, killnowait modes
- **Caller identification** — Disclose caller session ID via `disclose_me` option
- **Publisher identification** — Disclose publisher session ID to subscribers
- **Subscriber black/white listing** — `eligible` (whitelist) and `exclude` (blacklist) by session ID
- **Publisher exclusion** — `exclude_me` option (default true)
- **Session meta events** — `wamp.session.on_join`, `wamp.session.on_leave`
- **Session meta procedures** — `wamp.session.count`, `wamp.session.list`, `wamp.session.get`
- **Custom meta procedures** — `registerMetaProcedure()` for extensible meta RPC handlers
- **Call timeout** — Automatic timeout enforcement with `wamp.error.timeout`
- **Session lifecycle states** — `SessionState` enum (PENDING/ESTABLISHED/CLOSING/CLOSED)
- **Active sessions accessor** — `getActiveSessions()` snapshot in Realm
- **WAMP-CRA authentication** — HMAC-SHA256 challenge-response
- **Ticket authentication** — Simple token-based auth
- **Cryptosign authentication** — Ed25519 digital signatures
- **Authorization** — Role-based permissions: canPublish, canSubscribe, canCall, canRegister
- **Event retention** — Retained events delivered to new subscribers
- **Shared registrations** — Load-balancing policies: single, first, last, roundrobin, random

## Architecture

```mermaid
graph TD
  subgraph Adapter["WebSocket Adapter — adapter.websocket package"]
    AH["WampWebSocketHandler — HTTP Upgrade, wamp.2.json"]
    AF["WampWebSocketFilter — ENCODE/DECODE (AbstractDataFilter)"]
    AT["WebSocketWampTransport — bidirectional frame wiring<br/>(onFrame / injectFrame / tryReceive)"]
    AS["WebSocketWampService — session lifecycle, virtual threads"]
  end
  subgraph Core["Invariant Core — core package"]
    C1["Messages — Sessions — Router — Realms"]
    C2["Caller — Callee — Publisher — Subscriber"]
    C3["WampTransport SPI — InMemoryTransport (testing)"]
  end
  Adapter --> Core
```

The **core** layer contains pure WAMP protocol logic with no transport dependency. The **adapter** layer bridges the core to WebSocket: `WampWebSocketHandler` negotiates the `wamp.2.json` subprotocol during HTTP Upgrade; `WampWebSocketFilter` handles ENCODE/DECODE of WAMP JSON in WebSocket frames; `WebSocketWampTransport` provides bidirectional wiring with test hooks (`injectFrame`, `tryReceive`); `WebSocketWampService` drives the session lifecycle on virtual threads. New transports can be added by implementing the `WampTransport` SPI.

## Quick Start

### Simple RPC (Caller/Callee)

```java
var dealer = new Dealer();
var callerPair = InMemoryTransport.createPair();   // [0] caller side, [1] router side
var calleePair = InMemoryTransport.createPair();
var caller = new Caller(callerPair[0]);
var callee = new Callee(calleePair[0]);

// Register a procedure (Callee) — the Register message routes through the Dealer
callee.register("com.example.add", args -> {
    int a = ((Number) args.get(0)).intValue();
    int b = ((Number) args.get(1)).intValue();
    return List.of(a + b);
});
var registerMsg = (WampMessage.Register) calleePair[1].receive();
calleePair[1].send(dealer.handleRegister(registerMsg, calleePair[1]));
callee.handleRegistered((WampMessage.Registered) calleePair[0].receive());

// Call the procedure (Caller) — the Call dispatches to the Callee
var future = caller.call("com.example.add", List.of(3, 4));
var callMsg = (WampMessage.Call) callerPair[1].receive();
dealer.handleCall(callMsg, callerPair[1]);
callee.handleInvocation((WampMessage.Invocation) calleePair[0].receive());
dealer.handleYield((WampMessage.Yield) calleePair[1].receive());
caller.handleResult((WampMessage.Result) callerPair[0].receive());
// future.join().args() == [7]
```

### Simple Pub/Sub (Publisher/Subscriber)

```java
var broker = new Broker();
var subPair = InMemoryTransport.createPair();
var pubPair = InMemoryTransport.createPair();
var subscriber = new Subscriber(subPair[0]);
var publisher = new Publisher(pubPair[0]);

// Subscribe to a topic — the Subscribe is confirmed by the Broker
subscriber.onEvent(event -> System.out.println("Received: " + event.args()));
subscriber.subscribe("com.example.events");
var subscribeMsg = (WampMessage.Subscribe) subPair[1].receive();
subPair[1].send(broker.handleSubscribe(subscribeMsg, subPair[1]));
subscriber.handleSubscribed((WampMessage.Subscribed) subPair[0].receive());

// Publish an event — the Broker delivers it to the subscriber
publisher.publish("com.example.events", List.of("Hello, WAMP!"));
var publishMsg = (WampMessage.Publish) pubPair[1].receive();
broker.handlePublish(publishMsg, pubPair[1]);
subscriber.handleEventMessage(subPair[0].receive());
// Prints: Received: [Hello, WAMP!]
```

## Demos

The demo applications live in the top-level `demos` module (`ssg.legoflow.wamp.demo`):

### In-process demos (`demo/base/`) — use InMemoryTransport, no network required

| Demo | Description |
|---|---|
| [DemoWampAll](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/DemoWampAll.java) | Full feature tour of the WAMP module |
| [SimpleRpcDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/SimpleRpcDemo.java) | Caller/Callee RPC: register an "add" procedure, call it through a Dealer |
| [SimplePubSubDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/SimplePubSubDemo.java) | Publisher/Subscriber: subscribe to a topic, publish an event through a Broker |
| [MultiRealmDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/MultiRealmDemo.java) | Realm isolation: overlapping topic/procedure names in two independent realms |
| [CalculatorServiceDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/CalculatorServiceDemo.java) | RPC with add/subtract/multiply/divide and divide-by-zero error handling |
| [ChatRoomDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/base/ChatRoomDemo.java) | Pub/Sub fan-out with multiple subscribers and explicit unsubscribe lifecycle |

### WebSocket demos (`demo/websocket/`) — full adapter stack

| Demo | Description |
|---|---|
| [WsRpcDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/websocket/WsRpcDemo.java) | RPC call/response over a real WebSocket transport |
| [WsPubSubDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/websocket/WsPubSubDemo.java) | Pub/Sub with two independent subscribers over WebSocket |
| [FullWampServerDemo](../../demos/src/main/java/ssg/legoflow/wamp/demo/websocket/FullWampServerDemo.java) | Multi-realm concurrent RPC + Pub/Sub (stress/integration demo) |

Each demo has a corresponding test class that exercises it end-to-end.

## Build

```bash
mvn compile -pl wamp -am
mvn test -pl wamp
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../README.md) | [Root Architecture](doc/ARCHITECTURE.md)
