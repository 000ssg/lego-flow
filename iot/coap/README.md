
# Lego Flow CoAP Module

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-242-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.2.0-SNAPSHOT-blue.svg)]()

CoAP protocol module for the Lego Flow framework, providing constrained RESTful communication (RFC 7252) for IoT devices. The protocol core (`CoapClient` on the client side, `CoapServer` — resource registry, deduplication, observe — on the server side) is branch-agnostic at the MESSAGE level: only where the datagrams come from and go differs, so both the direct-socket branch and the DP/DF/service branch share one core:

```
CoAP Client / Server (application layer)
  -> Resource Handlers (GET, PUT, POST, DELETE on URI paths)
    -> Observe (RFC 7641: observer registry, server-push notifications)
      -> Blockwise Transfer (RFC 7959: Block1/Block2 for large payloads)
        -> Message Layer (CON/NON/ACK/RST, retransmission, deduplication)
          -> CoapDatagramSink (message seam: socket-channel send in the
             socket branch, manager-driven UdpDataChannel.sendTo in the
             DP/DF/service branch)
```

## Features

- **RFC 7252 CoAP** — Constrained Application Protocol with compact binary format
- **Message types** — Confirmable (CON), Non-confirmable (NON), Acknowledgement (ACK), Reset (RST)
- **REST methods** — GET, PUT, POST, DELETE mapped to CoAP request/response codes
- **Observe (RFC 7641)** — server-push notifications on resource state changes
- **Blockwise transfer (RFC 7959)** — Block1 (request) and Block2 (response) for large payloads
- **Resource discovery** — /.well-known/core endpoint with CoRE Link Format (RFC 6690) + multicast probing
- **Content-Format** — text/plain, application/link-format, xml, octet-stream, json, cbor
- **Reliability** — CON retransmission with exponential backoff, server deduplication by source + Message ID
- **Dual API** — sync + async (CompletableFuture) request variants
- **DP/DF/service branch** — `CoapClientService` / `CoapServerService` on the service-manager `UdpDataChannel`, sharing the exact same `CoapClient` / `CoapServer` core as the socket branch (D-30: the service branch is the module default — client-side throughput is tied, server-side delta below the keep-both threshold; the socket branch is kept as the measured high-rate alternative, ~18–20% ahead in the hottest server runs)

## Quick Start

### Start a server (socket branch)

```java
var server = new CoapServer(CoapServerConfig.withPort(5683));

var temperature = new CoapResource("temperature", "/temperature") {
    @Override
    public void handleGet(CoapExchange exchange) {
        exchange.respond(CoapCode.CONTENT, readSensor().getBytes(), 0); // ct=0 text/plain
    }
};
server.add(temperature);
server.start();
int port = server.getPort();
```

### Send a GET request (socket branch)

```java
var client = new CoapClient("127.0.0.1", port);   // RFC 7252 defaults: 2000 ms ACK, 4 retransmits
CoapResponse response = client.get("/temperature");
System.out.println(response.isSuccess() + " " + response.getPayloadString());
```

### Observe a resource for changes

```java
ObserveRelation relation = client.observe("/temperature", notification ->
    System.out.println("Updated: " + notification.getPayloadString()));
// ... state change ... resource.notifyObservers() pushes to the observer ...
client.cancelObserve(relation);
```

### Service branch (DP/DF)

The same core on the service-manager channel pipeline — no self-owned
channel or receive vthread, manager-driven `UdpDataChannel`:

```java
// Server: the unstarted shared core is available from build time —
// register resources BEFORE connect().
var server = CoapServerService.builder(0)   // ephemeral port
    .name("coap-server")
    .build();
server.server().add(temperature);           // the shared CoapServer core
server.connect(ctx);
int port = server.localPort();

// Client: family-matched datagram channel driven by the manager's selector.
var client = CoapClientService.builder("127.0.0.1", port)
    .ackTimeout(2000)                        // RFC 7252 default
    .maxRetransmit(4)                        // RFC 7252 default
    .build();
client.connect(ctx);
CoapResponse response = client.client().get("/temperature");
```

## Transport Branches

Both branches share one core (`CoapClient` on the client side, `CoapServer` on the server side); only where the datagrams come from and go differs (D-30):

| Branch | Client | Server | Datagram path |
|--------|--------|--------|---------------|
| Direct socket (measured high-rate alternative) | `CoapClient(config)` — own `DatagramChannel` + a dedicated receive vthread | `CoapServer` — own bound channel + a dedicated receive vthread + dedup-cleanup scheduler | Own-channel send (the `CoapDatagramSink` default) |
| DP/DF/service (module default) | `CoapClientService` | `CoapServerService` | Manager-driven `UdpDataChannel` — `sendTo` as the sink, `onDatagram` dispatch from the channel handler (the family-matched client channel, D-13b) |

The branch seam is the `CoapDatagramSink` functional interface (`send(ByteBuffer, SocketAddress)`): the socket branch passes its own channel, the service branch passes `UdpDataChannel::sendTo`. `CoapServer.setResponseSink(...)` redirects replies, observe notifications, and separate-response flushes; `CoapClient(config, sink)` + `CoapClient.onDatagram(ByteBuffer)` are the client-side pair. The `CoapServer` core is reused UNSTARTED by the service branch — no self-owned channel or receive vthread (`startDedupMaintenance()` instead of `start()`'s channel open).

**Bounded failure**: the client request path is bounded in both branches — `pending-future get(ackTimeout)` + CON retransmit with exponential backoff; a silent server fails the request after the retransmit budget (≈ `ackTimeout × (1 + 2 + … + 2^maxRetransmit)`), it never hangs.

The decision and the measurement evidence live in [doc/plans/enforce_dpdf/WIP.md](../../doc/plans/enforce_dpdf/WIP.md) (D-30).

## Package Structure

```
- ssg.legoflow.coap/
    - protocol/ — Message model: CoapMessage, CoapType (CON/NON/ACK/RST),
        CoapCode (methods + response codes), CoapVersion, CoapOption,
        CoapOptionRegistry, ContentFormat
    - codec/ — CoapCodec (message encode/decode), CoapOptionCodec (delta encoding)
    - server/ — CoapServer (resource registry, deduplication, observe
        register/deregister, separate responses, multicast; the
        CoapDatagramSink seam), CoapServerConfig
    - client/ — CoapClient (request construction, CON retransmit, observe
        dispatch; the sink seam), CoapClientConfig, CoapResponse,
        CoapObserveHandler
    - resource/ — CoapResource (URI path, handlers), CoapExchange,
        ResourceAttributes, WellKnownCoreResource, LinkFormatParser
    - observe/ — ObserveRegistry (RFC 7641 observer registry + notification
        delivery), ObserveRelation
    - block/ — BlockOption (SZX/M-flag encoding), BlockTransfer (assembly)
    - discovery/ — CoapDiscovery (multicast probe, non-blocking + selector),
        LinkFormatEntry
    - transport/ — CoapDatagramSink (the branch seam)
    - client.service/ — CoapClientService + CoapClientChannelHandler
    - server.service/ — CoapServerService + CoapServerChannelHandler
```

## Dependencies

This module depends on:
- `lego-flow-blocks` — DP/DF data processing primitives
- `lego-flow-service` — UDP transport (`UdpDataChannel`), lifecycle management, virtual threads

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
