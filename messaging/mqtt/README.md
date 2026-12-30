
# Lego Flow MQTT Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-366-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.2.0-SNAPSHOT-blue.svg)]()

MQTT protocol module for the Lego Flow framework, providing publish/subscribe messaging with broker and client implementations.

## Overview

This module implements MQTT v3.1.1 (OASIS) and v5.0 protocols, enabling Java applications to build message brokers and clients for IoT and real-time messaging. The architecture layers protocol handling on top of the framework's service and blocks abstractions:

```
MQTT Client / Broker (application layer)
  → Session Management (persistent/clean sessions, message queuing)
    → Topic Engine (topic tree, wildcard matching, retained messages)
      → QoS State Machines (QoS 0/1/2 delivery flows)
        → Packet Codec (binary encode/decode for all 15 packet types)
          → TCP Transport (service module channels)
```

## Features

- **MQTT v3.1.1 and v5.0** — dual protocol version support with version negotiation
- **Publish/Subscribe** — topic-based message routing with decoupled producers and consumers
- **QoS 0/1/2** — at most once, at least once, exactly once delivery guarantees
- **Topic wildcards** — single-level (+) and multi-level (#) subscription filters
- **Retained messages** — last message per topic stored and delivered to new subscribers
- **Last Will and Testament** — automatic message on ungraceful disconnect
- **Broker** — topic tree routing, session persistence, subscription management, client registry
- **Client** — keep-alive (PINGREQ/PINGRESP), inflight message tracking
- **Packet codec** — all 15 MQTT control packet types (CONNECT, CONNACK, PUBLISH, PUBACK, PUBREC, PUBREL, PUBCOMP, SUBSCRIBE, SUBACK, UNSUBSCRIBE, UNSUBACK, PINGREQ, PINGRESP, DISCONNECT, AUTH)
- **Dual API** — sync + async (CompletableFuture), procedural + functional styles

## Quick Start

### Start a broker

```java
var broker = new MqttBroker(MqttBrokerConfig.defaults());
broker.start();
```

### Connect a client and subscribe

```java
// Service-layer TCP client: the service opens the socket, runs the MQTT
// handshake, and exposes the connected core client
var clientService = MqttClientService.builder("localhost", 1883).build();
clientService.connect(ctx);
var client = clientService.getClient();
client.subscribe("home/temperature", QoS.AT_LEAST_ONCE, msg ->
    System.out.println("Temperature: " + msg.payloadAsString()));
```

### Publish a message

```java
client.publish("home/temperature", "22.5".getBytes(), QoS.AT_LEAST_ONCE, false);
```

### Retained message and last will

```java
// The will is part of the client config (sent in CONNECT)
var config = MqttClientConfig.defaults()
    .clientId("thermostat")
    .will(new WillMessage("home/thermostat/status", "offline".getBytes(), QoS.AT_LEAST_ONCE, true))
    .build();
var client = new MqttClient(config, transport); // transport: pipeline (service) or in-memory pair
client.connect();
client.publish("home/thermostat/status", "online".getBytes(), QoS.AT_LEAST_ONCE, true);
```

## Package Structure

```
- ssg.legoflow.messaging.mqtt/
    - protocol/ — Packet types (15), QoS enum, ReasonCode, MqttProperties, MqttVersion, will message model
    - broker/ — Broker implementation: client registry, session store, topic tree routing, auth/ACL
    - broker.service/ — MqttBrokerService + MqttBrokerChannelHandler (TCP service layer)
    - client/ — Client implementation: connect, subscribe, publish, auto-reconnect
    - client.service/ — MqttClientService + MqttClientChannelHandler (TCP service layer)
    - codec/ — Packet codec: encode/decode all 15 MQTT control packet types
    - topic/ — Topic engine: topic tree, wildcard matching (+, #), retained messages
    - transport/ — MqttTransport SPI (extends ByteTransport): in-memory, pipeline TCP, TLS, WebSocket
    - bridge/ — MqttBridge + InMemoryMqttBridge (cross-broker bridging)
    - persistence/ — MqttPersistenceAdapter + InMemoryPersistenceAdapter (offline queues)
```

## Demo Applications

The demo applications live in the top-level `demos` module (`ssg.legoflow.messaging.mqtt.demo`):

1. **[DemoMqttAll](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/DemoMqttAll.java)** — Full feature tour (send/receive, pub/sub, retained, sessions)
2. **[SimplePubSubDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/SimplePubSubDemo.java)** — Client publish/subscribe with QoS levels
3. **[WildcardTopicsDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/WildcardTopicsDemo.java)** — Wildcard matching (+, #) with multiple clients
4. **[QoSLevelsDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/QoSLevelsDemo.java)** — QoS 0/1/2 delivery flows
5. **[RetainedMessageDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/RetainedMessageDemo.java)** — Demonstrates retained messages and last will behavior
6. **[SessionPersistenceDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/SessionPersistenceDemo.java)** — Clean vs persistent sessions with offline message queuing
7. **[IoTSensorDemo](../../demos/src/main/java/ssg/legoflow/messaging/mqtt/demo/IoTSensorDemo.java)** — Sensor telemetry over MQTT topics

## Dependencies

This module depends on:
- `lego-flow-blocks` — DP/DF data processing primitives
- `lego-flow-service` — TCP transport, lifecycle management, virtual threads

---

**Part of the [Lego Flow](../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../README.md) | [Root Architecture](doc/ARCHITECTURE.md)
