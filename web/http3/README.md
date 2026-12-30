
# Lego Flow HTTP/3 — Full HTTP/3 over QUIC Implementation

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-558-brightgreen.svg)]()

Full HTTP/3 implementation compliant with RFC 9114, built on QUIC transport (RFC 9000) with QPACK header compression (RFC 9204). Provides stream multiplexing without head-of-line blocking, 0-RTT connection establishment, connection migration, and server push. Integrates with the existing `http` module — existing `HttpRouter` handlers work without modification.

## Architecture

```mermaid
graph TD
  S["Http3ServerService / Http3ClientService<br/>(service branch: UdpDataChannel on the<br/>SelectableChannelManager, demux by DCID)"] --> X["Http3UdpConnection<br/>(live RFC 9114 session + QPACK)"]
  A["Http3Server / Http3Client<br/>(prototype entry points, simulated transport)"] --> B["Http3Connection<br/>(stream dispatch, settings, GOAWAY)"]
  X --> Q["QuicUdpEndpoint<br/>(live QUIC: RFC 9001 protection,<br/>self-contained TLS 1.3 over CRYPTO,<br/>RFC 9002 loss recovery / congestion)"]
  B --> C["QuicStreamManager<br/>(stream lifecycle, request/response)"]
  B --> D["Http3Feature / Http3UpgradeHandler<br/>(HttpFeatureCategory.HTTP3, Alt-Svc)"]
  C --> E["Http3RequestAdapter<br/>(pseudo-header → HttpRequest → HttpRouter →<br/>response → HEADERS + DATA frames)"]
  E --> F["QpackEncoder / QpackDecoder<br/>(static table, dynamic table, encoder/decoder streams)"]
  F --> G["HTTP/3 Framing<br/>(DATA, HEADERS, CANCEL_PUSH, SETTINGS,<br/>PUSH_PROMISE, GOAWAY, MAX_PUSH_ID)"]
  G --> H["QUIC Transport Layer<br/>(connection, streams, packets, loss detection,<br/>congestion control, 0-RTT, migration)"]
```

## Features

> **Transport status** — the live path is real: `QuicUdpEndpoint` runs
> the RFC 9001 key schedule + packet/header protection and the
> self-contained RFC 8446 TLS 1.3 handshake over CRYPTO on a real
> kernel-UDP datagram path (RFC 9002 loss recovery and congestion
> gating wired to the send/receive cycle), and the channel-manager-
> driven service branch (`Http3ServerService` / `Http3ClientService`)
> provides the service-layer socket I/O (demux by DCID, live RFC 9114
> session + QPACK). The legacy `Http3Server` / `Http3Client` prototype
> path still runs on a simulated transport (in-process channels;
> `Http3Server.start()` does not bind a socket). Live cross-
> implementation interop, both references and both roles verified in
> `interop-tests`: the lego CLIENT role against the aioquic h3 server
> (`Http3AioquicInteropTest`) and lego in BOTH roles against the Caddy
> 2.11.9 h3 edge on quic-go v0.63.0 (`Http3CaddyInteropTest`) — see
> [doc/COMPLIANCE.md](doc/COMPLIANCE.md).

- **QUIC transport** (RFC 9000) — UDP-based, connection IDs, TLS 1.3 integration, loss detection, congestion control; the live endpoint (`QuicUdpEndpoint`) runs real kernel-UDP datagrams with golden-pinned RFC 9001 packet protection and RFC 9002 recovery *(see the status note above)*
- **Service branch** — `Http3ServerService` / `Http3ClientService` run the live endpoint through the channel-manager-driven service layer (`UdpDataChannel` on the `SelectableChannelManager`, demux by destination CID), with the branch-agnostic RFC 9114 session (`Http3UdpConnection`) — verified live in the 7-test L3 E2E
- **QPACK header compression** (RFC 9204) — static table (99 entries), dynamic table with encoder/decoder streams, no head-of-line blocking
- **Stream multiplexing** — concurrent streams over a single QUIC connection, no head-of-line blocking at transport level
- **0-RTT connection establishment** — resumed connections send application data with the first flight
- **Connection migration** — address migration via connection IDs (`QuicConnection.migrate`)
- **Server push** — HTTP/3 PUSH_PROMISE with configurable push (`Http3Config.enablePush`)
- **Alt-Svc discovery** — advertise HTTP/3 availability to HTTP/1.1 and HTTP/2 clients (`Http3UpgradeHandler`)
- **HttpRouter bridge** — `Http3RequestAdapter` maps HTTP/3 streams to `HttpRequest`/`HttpResponse`; no handler changes needed
- **Http3Feature** — plugs into the `http` module's feature system (`HttpFeatureCategory.HTTP3`)
- **TLS 1.3 handshake** (RFC 8446) — self-contained message-level handshake over CRYPTO (`QuicTlsHandshake` + `QuicTls13*`: x25519, transcript, key schedule, CertificateVerify), golden-pinned against RFC 8448 §3; the SSLEngine-based `QuicTlsEngine` remains as the superseded prototype
- **QPACK dynamic table instructions** — encoder instructions (Insert With Name/Literal, Duplicate, Set Capacity), decoder instructions (Section Ack, Stream Cancel, Insert Count Increment)
- **HTTP/3 client requests** — QPACK-encoded HEADERS frames, DATA frames for body, proper response parsing (`Http3Client.send` / `sendAsync`)

## Quick Start

### Minimal HTTP/3 Server

```java
var server = new Http3Server(Http3Config.defaults());
server.router().get("/hello", (ctx, req) ->
    HttpResponse.of(HttpStatus.OK, "Hello, HTTP/3!"));
```

### HTTP/3 Client

```java
var client = new Http3Client(Http3Config.defaults());
var connection = client.connect();

var request = HttpRequest.of(HttpMethod.GET, "http://localhost:8443/hello");
var response = client.send(request);
```

### 0-RTT Resumption

```java
var client = new Http3Client(Http3Config.defaults().enable0Rtt(true));
client.setZeroRttEnabled(true);

// First connection: full handshake
var resp1 = client.send(HttpRequest.of(HttpMethod.GET, "http://example.com/api"));

// Subsequent connection: 0-RTT, data sent with first packet
var resp2 = client.send(HttpRequest.of(HttpMethod.GET, "http://example.com/api"));
```

### Server Push

```java
var server = new Http3Server(Http3Config.defaults().enablePush(true));

// After handling the request, promise the stylesheet on a reserved stream
var pushRequest = HttpRequest.of(HttpMethod.GET, "/style.css");
var pushResponse = HttpResponse.of(HttpStatus.OK, "body { color: black; }");
server.handlePushPromise(connection, requestStream, pushId, pushRequest, pushResponse);
```

### Alt-Svc Advertisement

```java
// On an existing HTTP/1.1 or HTTP/2 server, advertise HTTP/3 availability
var altSvc = new Http3UpgradeHandler().generateAltSvcHeader("localhost", 8443);
response.getHeaders().set("alt-svc", altSvc);
```

## Standard Profiles

`Http3Profiles` provides `HttpFeatureSet` values that bundle the http module's categories with the `Http3Feature`:

| Profile Method    | Feature Set                                                      |
|-------------------|------------------------------------------------------------------|
| serverHttp3()     | CORE, TRANSFER, CONNECTION + HTTP3                               |
| clientHttp3()     | CORE, TRANSFER, CONNECTION + HTTP3                               |
| serverHttp3Full() | CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA, SECURITY + HTTP3 |

Connection-level settings (max concurrent streams, QPACK table capacity, push, 0-RTT, idle timeout) are configured per connection via `Http3Config`.

## Package Layout

| Package       | Classes                                                            |
|---------------|--------------------------------------------------------------------|
| (root)      | Http3Connection, Http3Frame, Http3FrameCodec, Http3FrameType, Http3Settings, Http3ErrorCode |
| `quic/`     | QuicConnection, QuicStream, QuicStreamManager, QuicStreamState, QuicPacket, QuicPacketCodec, QuicPacketType, QuicFrame, QuicFrameType, QuicSettings, QuicErrorCode, QuicFlowControl, QuicTlsEngine, QuicLossDetection, QuicCongestionController, QuicConnectionState |
| `qpack/`    | QpackEncoder, QpackDecoder, QpackStaticTable, QpackDynamicTable, QpackHuffman |
| `server/`   | Http3Server, Http3ServerHandler, Http3RequestAdapter               |
| `client/`   | Http3Client                                                        |
| `feature/`  | Http3Feature, Http3UpgradeHandler (Alt-Svc)                        |
| `config/`   | Http3Config, Http3Profiles                                         |
| `transport/` | Http3Transport, InMemoryHttp3Transport                             |

## Demo Programs

The demo applications live in the top-level `demos` module (`ssg.legoflow.http3.demo`):

| Demo                | Description                                              |
|---------------------|----------------------------------------------------------|
| [SimpleHttp3Server](../../demos/src/main/java/ssg/legoflow/http3/demo/SimpleHttp3Server.java)   | Minimal HTTP/3 server — hello world over QUIC            |
| [MultiplexingDemo](../../demos/src/main/java/ssg/legoflow/http3/demo/MultiplexingDemo.java)    | Multiple concurrent streams without head-of-line blocking|
| [ZeroRttDemo](../../demos/src/main/java/ssg/legoflow/http3/demo/ZeroRttDemo.java)         | 0-RTT connection resumption with early data              |
| [ConnectionMigrationDemo](../../demos/src/main/java/ssg/legoflow/http3/demo/ConnectionMigrationDemo.java) | Connection migration across network changes           |
| [ServerPushDemo](../../demos/src/main/java/ssg/legoflow/http3/demo/ServerPushDemo.java)      | Server push with HTTP/3 PUSH_PROMISE                     |
| [DemoHttp3All](../../demos/src/main/java/ssg/legoflow/http3/demo/DemoHttp3All.java)        | Comprehensive demo: all features including TLS handshake, QPACK dynamic table |

Each demo has a corresponding test class in the `demos` module.

## Build

```bash
mvn compile -pl http3 -am
mvn test -pl http3
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Web Module README](../README.md) | [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
