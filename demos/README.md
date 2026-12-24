
# Lego Flow Demos

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-787-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()

End-to-end integration demos exercising cross-module scenarios in the Lego Flow framework.

## Demo Categories

| Category | Description |
|----------|-------------|
| **Cluster** | Multi-node clustering (partition tolerance, cache coherence, leader election, discovery) |
| **Messaging** | Cross-protocol messaging (NATS, Kafka, AMQP, MQTT) |
| **HTTP** | Server-client integration, load balancing, sticky sessions |
| **Protocol** | Protocol-specific demos (SIP, RTP, DNS, Redis, etc.) |

## Multi-Protocol Compositions

| Demo | Composition | Benefit / drawback |
|------|-------------|--------------------|
| `ssg.legoflow.demos.bridge.MqttCoapBridgeDemo` | MQTT ↔ CoAP bridge in both directions: sensor MQTT publishes surface as CoAP resource reads; CoAP PUTs publish back onto the MQTT command topic | Each protocol stays native on its side — no translation on the media path, MQTT QoS/retained semantics preserved — at the cost of a second hop and a stateful topic ↔ resource mapping |
| `ssg.legoflow.demos.media.RtspRtpMediaDemo` | An RTSP control session (DESCRIBE/SETUP/PLAY/PAUSE/TEARDOWN state machine) drives a real RTP media flow: 25 packets per PLAY phase on loopback UDP, continuous sequence across the paused interval, decoded through the client's jitter buffer | Control channel (TCP, session state) and media channel (UDP, no head-of-line blocking) stay separate and each module is reusable alone — at the cost of two transports, two negotiated port pairs, and a demo-side media pump standing in for an encoder |
| `ssg.legoflow.http.demo.multi.AuthenticatedClientServerDemo` | The HTTP add-ons coupled with the HTTP core on real sockets: the lego socket client ↔ the lego `HttpServerHost` carrying `AuthMiddleware` + `BasicAuthScheme` (401 challenge / 200 / wrong-401 / excluded-path 200), and the same origin behind a lego `ForwardProxyServer` with Basic proxy auth (407 / origin-401 / full chain 200 with both credential pairs) | The add-ons are demonstrated composing on the wire, not on in-memory fakes — the client, both servers, and both auth layers are lego code on loopback TCP |
| `ssg.legoflow.http.demo.ServiceBranchServerClientDemo` | The HTTP service branch composed end-to-end: the lego `HttpClientService` (service client, per-exchange connection on the channel manager) ↔ the lego `HttpServerService` (service server on the manager's selector) — GET, POST body echo, 404, request-count settle, both driven through `HttpExchangeCore` | The service branch is demonstrated on the production wire path (channel manager + `DataChannel` ring transport), not on in-memory fakes — the same exchange core the socket branch runs, verified in the other transport branch |

## Running Demos

```bash
# Run all demos via Gradle
./gradlew :demos:test

# Run specific demo
./gradlew :demos:test --tests "*PartitionToleranceDemoTest*"
```

## Note

This module is a development/test harness. No library code is published.
