
# Lego Flow HTTP — Full HTTP/1.1 Implementation

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Version](https://img.shields.io/badge/Version-0.1.0-blue.svg)]()
[![License](https://img.shields.io/badge/License-MIT-green.svg)]()
[![Tests](https://img.shields.io/badge/Tests-644-brightgreen.svg)]()

Full RFC 2616 HTTP/1.1 implementation with a pluggable feature system, SSL/TLS support, WebSocket upgrade, static content serving, and standard profiles for server and client configurations. Real socket transport both ways: the `HttpClient` performs actual TCP request/response exchanges, and `HttpServerHost` puts any request handler (router, auth middleware, lambda) on a real port.

## Features by Category

- **CORE** — HTTP request/response parsing, status codes, methods
- **TRANSFER** — Chunked transfer encoding, content-length handling, stream-oriented partial data accumulation
- **CONTENT** — Content negotiation with q-factor weighting, media types, charset
- **CACHING** — ETag generation, If-Modified-Since, 304 Not Modified responses
- **CONNECTION** — Keep-alive, connection lifecycle management
- **ENTITY** — Entity body handling, byte range requests
- **METADATA** — Date, Server, User-Agent header management
- **SECURITY** — SSL/TLS as DataFilter, HSTS (RFC 6797)
- **WEBSOCKET** — WebSocket upgrade handshake (RFC 6455)
- **STATIC** — Static file serving, directory listings
- **CLUSTER** — Sticky sessions, cache coherence features

## Quick Start

### Minimal Server

```java
var config = new ServerConfig(StandardProfiles.serverMinimal());
config.setPort(8080);
var server = new HttpServer("my-server", config);

server.getRouter().get("/hello", (ctx, req) ->
    HttpResponse.of(HttpStatus.OK, "Hello, World!"));
```

### Socket Server

```java
var router = new HttpRouter();
router.get("/hello", (ctx, req) -> HttpResponse.of(HttpStatus.OK, "Hello, World!"));
var host = HttpServerHost.of("127.0.0.1", 0, router); // port 0 = ephemeral
host.start();
// host.getPort() resolves the real binding; host.close() stops it
```

### Minimal Client

```java
var client = new HttpClient(new ClientConfig(StandardProfiles.clientMinimal()));

var request = HttpRequest.of(HttpMethod.GET, "/hello");
var response = client.send("localhost", 8080, request); // real TCP exchange
```

The client is one request per connection (`Connection: close`); the
`ClientConfig` read timeout (30 s default) bounds the whole exchange.

### Feature Configuration

```java
var config = new ServerConfig(StandardProfiles.serverStandard());
config.setPort(8443);

var ssl = new SslConfig();
ssl.setKeystorePath("/etc/ssl/keystore.jks");
ssl.setKeystorePassword("changeit");
config.setSslConfig(ssl);

var server = new HttpServer("secure-server", config);
```

## Standard Profiles

| Profile            | Categories Included                                              |
|--------------------|------------------------------------------------------------------|
| SERVER_MINIMAL     | CORE, TRANSFER, CONNECTION                                       |
| SERVER_STANDARD    | CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA   |
| SERVER_FULL        | All categories                                                   |
| CLIENT_MINIMAL     | CORE, TRANSFER                                                   |
| CLIENT_STANDARD    | CORE, TRANSFER, CONTENT, CONNECTION, ENTITY, METADATA            |
| CLIENT_FULL        | CORE, TRANSFER, CONTENT, CONNECTION, ENTITY, METADATA, SECURITY, WEBSOCKET |

## Demo Programs

Runnable demos live in the top-level `demos` module (`ssg.legoflow.http.demo`), organized by complexity tier:

| Category | Demos |
|----------|-------|
| **All** | [DemoHttpAll](../../demos/src/main/java/ssg/legoflow/http/demo/DemoHttpAll.java) (full feature tour) |
| **Server** | [MinimalServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/MinimalServer.java), [StaticFileServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/StaticFileServer.java), [UserManagementServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/UserManagementServer.java), [SecureServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/SecureServer.java) (SSL+HSTS), [WebSocketServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/WebSocketServer.java), [CachingServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/CachingServer.java), [FullFeaturedServer](../../demos/src/main/java/ssg/legoflow/http/demo/server/FullFeaturedServer.java) |
| **Client** | [MinimalClient](../../demos/src/main/java/ssg/legoflow/http/demo/client/MinimalClient.java), [AdaptiveClient](../../demos/src/main/java/ssg/legoflow/http/demo/client/AdaptiveClient.java) (content negotiation headers), [RangeClient](../../demos/src/main/java/ssg/legoflow/http/demo/client/RangeClient.java), [SecureClient](../../demos/src/main/java/ssg/legoflow/http/demo/client/SecureClient.java), [WebSocketClient](../../demos/src/main/java/ssg/legoflow/http/demo/client/WebSocketClient.java) |
| **Multi** | [MultiServerDemo](../../demos/src/main/java/ssg/legoflow/http/demo/multi/MultiServerDemo.java), [ClientServerPairDemo](../../demos/src/main/java/ssg/legoflow/http/demo/multi/ClientServerPairDemo.java), [LoadBalancedDemo](../../demos/src/main/java/ssg/legoflow/http/demo/multi/LoadBalancedDemo.java), [AuthenticatedClientServerDemo](../../demos/src/main/java/ssg/legoflow/http/demo/multi/AuthenticatedClientServerDemo.java) (client + authed server + forward proxy, all on real sockets) |

Each demo has a corresponding test class in the `demos` module exercising it end-to-end.

## Protocol Codec Design

All ByteBuffer-based codecs (`ChunkedCodec`, `WebSocketFrameCodec`, `HttpProtocolCodec`) handle partial TCP reads gracefully. Each codec maintains an internal accumulator buffer, parses complete protocol units as they become available, and saves any remainder for the next read. Callers do not need to pre-assemble complete messages before invoking the codec. See [Architecture](doc/ARCHITECTURE.md) for details.

## Build

```bash
mvn compile -pl http -am
mvn test -pl http
```

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Web Module README](../README.md) | [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
