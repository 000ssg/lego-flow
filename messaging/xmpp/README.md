
# Lego Flow XMPP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-292-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.2.0-SNAPSHOT-blue.svg)]()

XMPP protocol module for the Lego Flow framework, providing presence, messaging, roster management, and IoT extensions.

## Overview

This module implements XMPP core (RFC 6120) and XMPP Instant Messaging (RFC 6121) with IoT extensions, enabling Java applications to build real-time communication and machine-to-machine systems. The core is **headless and socket-free** — the protocol is wired to the `ByteTransport` byte-level SPI, and real TCP is owned exclusively by the service layer:

```
IoT Extensions (XEP-0323/0325/0347: sensor data, control, discovery)
  → IM Features (presence, messaging, roster, MUC)
    → Stanza Processing (message, presence, iq routing and handling)
      → Stream Management (XEP-0198: acks, resumption)
        → SASL Authentication + TLS Negotiation
          → XML Stream (open/close, feature negotiation)
            → ByteTransport SPI (InMemoryXmppTransport for tests/demos, PipelineXmppTransport for real TCP)
              → Service Layer (XmppClientService / XmppServerService + SelectableChannelManager)
```

The protocol core (`XmppClient`, `XmppServer`, `XmppCodec`, `XmppStream`) never touches a `SocketChannel`/`Selector` directly — it reads and writes through the injected transport. `InMemoryXmppTransport` backs unit tests and demos; `PipelineXmppTransport` (driven by the `SelectableChannelManager` selector thread) backs production. The service layer is the only layer that owns real channels.

## Features

- **XMPP Core (RFC 6120)** — XML stream establishment, TLS negotiation, SASL authentication *(STUB — the PLAIN/SCRAM encoding is real but the exchange is simulated; `login()` does not authenticate with the server — see [doc/COMPLIANCE.md](doc/COMPLIANCE.md) §6.1)*, resource binding
- **XMPP IM (RFC 6121)** — presence (available, away, dnd, xa), messaging, roster with subscription states
- **IoT Sensor Data (XEP-0323)** — read sensor values, momentary/historical data requests *(local registry reads are real; the remote path is a STUB — a fabricated empty response, no IQ sent)*
- **IoT Control (XEP-0325)** — set actuator values, control commands with confirmation *(local applies are real; the remote path is a STUB — simulated success, no IQ sent)*
- **IoT Discovery (XEP-0347)** — device registration, discovery, and provisioning
- **Multi-User Chat (XEP-0045)** — room creation, join/leave, occupant management, room messages
- **Publish-Subscribe (XEP-0060)** — node creation, item publish, subscription management
- **Stream Management (XEP-0198)** — stanza acknowledgement, session resumption after disconnect
- **Headless server** — socket-free core; connections are fed through `XmppServer.handleConnection(ByteTransport)`, real TCP owned by the service layer
- **Transport-injected client** — `new XmppClient(transport)` wires the protocol to any byte-level transport; the no-arg client remains for in-memory use
- **Transport SPI** — the shared `ByteTransport` byte-level SPI, implemented by `InMemoryXmppTransport` (tests/demos) and `PipelineXmppTransport` (production, selector-thread driven)
- **Service layer** — `XmppClientService` / `XmppServerService` drive real TCP through `SelectableChannelManager`; zero raw sockets in the protocol core
- **Stanza types** — message (chat, groupchat, headline), presence, iq (get, set, result, error)
- **Dual API** — sync + async (CompletableFuture), procedural + functional styles

## Quick Start

### Connect and send a message (service layer, real TCP)

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx);
manager.startEventLoop();

var serverService = XmppServerService.builder().port(5222).build();
serverService.connect(ctx);   // non-blocking listener owned by the manager

var clientService = XmppClientService.builder("localhost", 5222).build();
clientService.connect(ctx);
var client = clientService.getClient();

var config = XmppClientConfig.defaults("localhost", "example.com");
client.connect(config);
client.login("alice", "secret");
client.sendMessage(new JID("bob", "example.com", null), "Hello from Lego Flow!");
```

### In-memory (no TCP, for tests and demos)

```java
var pair = InMemoryXmppTransport.createPair();
var client = new XmppClient(pair[0]);
var config = XmppClientConfig.defaults("localhost", "example.com");
client.connect(config);
client.login("alice", "secret");
client.sendMessage(new JID("bob", "example.com", null), "Hello");
client.flushOutbound();   // bytes land in the peer's in-memory queue
```

### Manage presence

```java
var pm = client.getPresenceManager();
pm.addPresenceListener((jid, presence) ->
    System.out.println(presence.from() + " is " + presence.show()));
pm.sendPresence(PresenceShow.AVAILABLE, "Online and ready");
```

### Read IoT sensor data (XEP-0323)

```java
var sensorData = client.getSensorManager()
    .requestSensorData(new JID("sensor", "example.com", null)).join();
sensorData.fields().forEach(field ->
    System.out.println(field.name() + " = " + field.value() + " " + field.unit()));
```

### Control an IoT device (XEP-0325)

```java
client.getControlManager().sendControl(
    new JID("actuator", "example.com", null),
    List.of(ControlParameter.ofDouble("targetTemperature", 22.5))).join();
```

## Package Structure

```
- ssg.legoflow.xmpp/
    - stream/ — XML stream lifecycle: open, features, close, error, restart; XmppCodec (stanza-boundary reassembly)
    - auth/ — SASL authentication (PLAIN, SCRAM-SHA-1/256), TLS negotiation
    - core/ — Stanza model: sealed Stanza hierarchy (message, presence, iq), JID, StanzaError, StanzaType
    - roster/ — Roster / RosterItem / RosterListener: contact list, subscription states, groups
    - presence/ — PresenceManager / PresenceListener: initial presence, directed presence, probes
    - muc/ — Multi-User Chat (XEP-0045): rooms, occupants, roles, room messages
    - pubsub/ — Publish-Subscribe (XEP-0060): nodes, items, subscriptions
    - iot/ — IoT extensions: sensor data (XEP-0323), control (XEP-0325), discovery (XEP-0347)
    - sm/ — Stream Management (XEP-0198): acks, resumption, unacknowledged stanza queue
    - client/ — XmppClient (transport-injected), XmppClientConfig, listeners
    - client.service/ — XmppClientService + XmppClientChannelHandler (DP/DF, real TCP)
    - server/ — XmppServer (headless, handleConnection(ByteTransport))
    - server.service/ — XmppServerService + XmppServerChannelHandler (DP/DF, real TCP)
    - transport/ — InMemoryXmppTransport (tests/demos), PipelineXmppTransport (production) — ByteTransport implementations
```

## Demo Applications

The demo applications live in the top-level `demos` module (`ssg.legoflow.xmpp.demo`):

1. **[DemoXmppAll](../../demos/src/main/java/ssg/legoflow/xmpp/demo/DemoXmppAll.java)** — Full feature tour (chat, presence, roster, IoT)
2. **[SimpleChatDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/SimpleChatDemo.java)** — Two clients exchange messages
3. **[PresenceDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/PresenceDemo.java)** — Presence statuses (online/away/dnd) and subscription management
4. **[RosterDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/RosterDemo.java)** — Roster management: add/remove contacts, groups
5. **[IoTSensorDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/IoTSensorDemo.java)** — Register an IoT sensor, publish data, respond to read requests
6. **[IoTControlDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/IoTControlDemo.java)** — Register an actuator, handle control commands, confirm actions
7. **[IoTDiscoveryDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/IoTDiscoveryDemo.java)** — Register things, search by tags, claim ownership (XEP-0347)
8. **[SmartHomeDemo](../../demos/src/main/java/ssg/legoflow/xmpp/demo/SmartHomeDemo.java)** — Multi-device smart home with sensors, controls, and discovery

## Dependencies

This module depends on:
- `lego-flow-blocks` — DP/DF data processing primitives
- `lego-flow-service` — TCP transport, lifecycle management, virtual threads

---

**Part of the [Lego Flow](../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../README.md) | [Root Architecture](doc/ARCHITECTURE.md)
