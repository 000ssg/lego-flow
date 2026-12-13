# mqtt — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `MqttTransport` is a `ByteTransport` SPI
with in-memory, pipeline-TCP, TLS, and WebSocket implementations;
`MqttBrokerService`/`MqttClientService` are the service-layer wrappers.

## Entry Points

| Class | Role |
|-------|------|
| `MqttBroker` | Client registry, `TopicTree` routing (+ / # wildcards), session store, TLS, keep-alive, session expiry |
| `MqttClient` | Connect, subscribe, publish, auto-reconnect, keep-alive |
| `MqttCodec` | All 15 control packet types with a stream-oriented accumulator |
| `MqttTransport` | Byte-level SPI: in-memory / pipeline TCP / TLS / WebSocket |
| `MqttBrokerService` / `MqttClientService` | Service-layer integration |

## Scenarios

### Pub/sub on the in-memory pair (the unit-test canonical shape)

```java
var broker = new MqttBroker(MqttBrokerConfig.minimal()); broker.start();
var pair = InMemoryMqttTransport.createPair();
broker.handleConnection(pair[0]);
var client = new MqttClient(MqttClientConfig.defaults().clientId("x").build(), pair[1]);
client.connect().get(5, TimeUnit.SECONDS);
client.subscribe("sensors/#", QoS.AT_LEAST_ONCE, (topic, payload, qos, retain) -> { ... });
client.publish("sensors/temp", bytes, QoS.AT_LEAST_ONCE, false);
```

### Bridging MQTT to another protocol

The bridge subscribes on MQTT and feeds the other protocol's API (or vice
versa) — see `MqttCoapBridgeDemo` in the `demos` module (both directions,
in-house broker + in-house CoAP server).

## Demos

- `demos` `MqttCoapBridgeDemo` — MQTT ↔ CoAP bridge, both directions
- The module E2E suite covers retained messages, QoS 1 redelivery, and
  session expiry.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
