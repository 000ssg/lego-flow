
# Lego Flow HTTP/2 — Full HTTP/2 Implementation

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-238-brightgreen.svg)]()

Full HTTP/2 implementation compliant with RFC 7540 and RFC 9113. Provides binary framing, HPACK header compression, stream multiplexing with flow control, server push, and H2c upgrade. Integrates with the existing `http` module — existing `HttpRouter` handlers work without modification.

## Features

- **Binary framing** — all 10 frame types (DATA, HEADERS, PRIORITY, RST_STREAM, SETTINGS, PUSH_PROMISE, PING, GOAWAY, WINDOW_UPDATE, CONTINUATION)
- **HPACK header compression** — static table (61 entries), dynamic table with configurable size, Huffman coding (RFC 7541)
- **Stream multiplexing** — concurrent streams over a single TCP connection, full stream state machine per RFC 7540 §5
- **Flow control** — connection-level and stream-level windows, automatic WINDOW_UPDATE emission
- **Server push** — PUSH_PROMISE frames with configurable push policy
- **H2c** — cleartext prior-knowledge HTTP/2 (RFC 9113 §8.3): the `Http2Config.h2c()` scheme, the 24-byte client preface, and the HTTP/1.1 → HTTP/2 upgrade handshake
- **Service branch (DP/DF/service)** — `Http2ServerService` (the manager's accept path, a long-lived per-connection frame loop, a persistent multiplexed connection) and `Http2ClientService` (one persistent connection, sequential requests over it) on the manager-driven channel datapath
- **HttpRouter bridge** — `Http2RequestAdapter` maps HTTP/2 streams to `HttpRequest`/`HttpResponse`; no handler changes needed
- **Http2Feature** — plugs into the `http` module's feature system (`HttpFeatureCategory.HTTP2`)
- **Standard profiles** — `Http2Profiles.serverHttp2()`, `clientHttp2()`, `serverHttp2Full()`

## Quick Start

### Minimal HTTP/2 Server

```java
var server = new Http2Server(Http2Config.defaults());
server.router().get("/hello", (ctx, req) ->
    HttpResponse.of(HttpStatus.OK, "Hello, HTTP/2!"));
```

### HTTP/2 Client

```java
var client = new Http2Client(Http2Config.defaults());

var request = HttpRequest.of(HttpMethod.GET, "http://localhost:8443/hello");
request.getHeaders().set(HttpHeaders.HOST, "localhost");
var frames = client.sendRequest(request);
```

### Enabling HTTP/2 in an HTTP Feature Set

```java
var config = new ServerConfig(Http2Profiles.serverHttp2());
config.setPort(8443);
var server = new HttpServer("h2-server", config);
```

### Server Push

```java
var config = Http2Config.defaults().enablePush(true);
var server = new Http2Server(config);

// After the request response, push the stylesheet on a reserved stream
var pushRequest = HttpRequest.of(HttpMethod.GET, "/style.css");
var pushResponse = HttpResponse.of(HttpStatus.OK, "body { color: black; }");
var pushFrames = server.handlePushPromise(connection, requestStream.streamId(),
    pushRequest, pushResponse);
```

### HTTP/2 Service Branch (h2c over the manager datapath)

```java
// Server: the manager's accept path, a long-lived multiplexed connection
var server = Http2ServerService.builder("127.0.0.1", 8443,
        (ctx, req) -> HttpResponse.of(HttpStatus.OK, "hello h2"))
    .name("h2-server")
    .config(Http2Config.h2c())
    .build();
server.connect(ctx);

// Client: ONE persistent connection, sequential requests over it
var client = Http2ClientService.builder("127.0.0.1", server.port())
    .name("h2-client")
    .build();
client.connect(ctx);
HttpResponse response = client.send(
    ssg.legoflow.http.core.HttpRequest.of(ssg.legoflow.http.core.HttpMethod.GET, "/hello"));
```

### H2c Upgrade (cleartext HTTP/2)

```java
var upgradeHandler = new Http2UpgradeHandler();
if (upgradeHandler.isH2cUpgradeRequest(request)) {
    var response = upgradeHandler.createH2cUpgradeResponse();   // 101 Switching Protocols
    var connection = upgradeHandler.upgradeToH2c(request);
}
```

## Standard Profiles

`Http2Profiles` provides `HttpFeatureSet` values that bundle the http module's categories with the `Http2Feature`:

| Profile Method    | Feature Set                                                |
|-------------------|------------------------------------------------------------|
| serverHttp2()     | CORE, TRANSFER, CONNECTION + HTTP2                         |
| clientHttp2()     | CORE, TRANSFER, CONNECTION + HTTP2                         |
| serverHttp2Full() | CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA, SECURITY + HTTP2 |

Connection-level settings (max concurrent streams, initial window size, push) are configured per connection via `Http2Config` (`Http2Settings` defaults: 100 concurrent streams, 65535 initial window).

## Package Layout

| Package       | Classes                                                            |
|---------------|--------------------------------------------------------------------|
| `frame/`      | Http2FrameType, Http2Frame, Http2FrameCodec, Http2Flags, Http2ErrorCode |
| `hpack/`      | HpackEncoder, HpackDecoder, HpackStaticTable, HpackDynamicTable, HpackHuffman |
| `stream/`     | Http2Stream, Http2StreamState, Http2StreamManager, Http2FlowControl |
| `connection/` | Http2Settings, Http2Connection, Http2ConnectionPreface            |
| `server/`     | Http2Server, Http2ServerHandler, Http2RequestAdapter, Http2ServerService, Http2ServerChannelHandler |
| `client/`     | Http2Client, Http2ClientService                                    |
| `feature/`    | Http2Feature, Http2UpgradeHandler                                 |
| `config/`     | Http2Config, Http2Profiles                                        |
| `transport/`  | Http2Transport, InMemoryHttp2Transport, PipelineHttp2Transport    |

## Demo Programs

The demo applications live in the top-level `demos` module (`ssg.legoflow.http2.demo`):

| Demo                | Description                                              |
|---------------------|----------------------------------------------------------|
| [DemoHttp2All](../../demos/src/main/java/ssg/legoflow/http2/demo/DemoHttp2All.java)        | Full feature tour                                         |
| [SimpleHttp2Server](../../demos/src/main/java/ssg/legoflow/http2/demo/SimpleHttp2Server.java)   | Minimal HTTP/2 server — hello world over TLS             |
| [MultiplexingDemo](../../demos/src/main/java/ssg/legoflow/http2/demo/MultiplexingDemo.java)    | Multiple concurrent streams over a single connection     |
| [ServerPushDemo](../../demos/src/main/java/ssg/legoflow/http2/demo/ServerPushDemo.java)      | Server push with PUSH_PROMISE frames                     |
| [H2cUpgradeDemo](../../demos/src/main/java/ssg/legoflow/http2/demo/H2cUpgradeDemo.java)      | HTTP/1.1 → HTTP/2 cleartext upgrade                      |
| [FlowControlDemo](../../demos/src/main/java/ssg/legoflow/http2/demo/FlowControlDemo.java)     | Connection and stream flow control with large payloads   |

Each demo has a corresponding test class in the `demos` module.

## Build

```bash
mvn compile -pl http2 -am
mvn test -pl http2
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Web Module README](../README.md) | [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
