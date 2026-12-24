# web / http — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **http** module is a full RFC 2616 HTTP/1.1 implementation with a pluggable feature system. It supports SSL/TLS, WebSocket upgrade, static content serving, content negotiation, caching, and byte ranges. Features are organized into categories and assembled into standard profiles for common server and client configurations.

## Key Interfaces

### HttpRequest / HttpResponse
Core message types representing HTTP request and response. Carry headers, body, method, status, and URI information.

### HttpService
Service abstraction for handling HTTP requests — extends the service module's `Service<I,O>` pattern.

### HttpFeature
Pluggable unit of HTTP functionality. Each feature belongs to an `HttpFeatureCategory` and can be independently enabled/disabled.

### HttpFeatureSet
Mutable collection of features assembled for a specific use case (extended in place via `add()`/`remove()`, which return `this`). Created via `HttpFeatureRegistry` or standard profiles.

### HttpRouter
Request routing to handlers based on path, method, and content type.

### HttpServer / HttpClient / HttpServerHost / the service branch
- **HttpServer** — the transport-agnostic DP/DF service: routes and dispatches, owns no socket.
- **HttpExchangeCore** — the branch-neutral exchange logic the ONE core both transport branches drive (the D-14 "both branches, one core" shape the DNS module uses): `prepareRequest` (Host / Content-Length / `Connection: close`), `readRequest` (headers + CL body, 1 MiB cap), `writeResponse`, `readResponse(ByteTransport, Duration)` (the overall-deadline response read), and `serveExchange` (the per-connection read → parse → dispatch → write loop). Only the byte source/sink may differ per branch — never fork this logic.
- **HttpServerHost** — the SOCKET-BOUND server: accept loop on virtual threads driving `HttpExchangeCore.serveExchange` over raw socket streams, dispatch to any `HttpRequestHandler` (router / middleware / lambda). `HttpServerHost.of(addr, port, router)` adapts a router.
- **HttpServerService** / **HttpServerChannelHandler** — the SERVICE-BOUND server (DP/DF/service branch): a non-blocking `ServerSocketChannel` on the channel manager's selector; per-connection `PipelineHttpTransport` (created idempotently from BOTH `onConnect` and the first `onRead` — D-16) exposed through a stream view to the same `serveExchange`; the D-12 flush-before-close teardown (drain → remove → close → close the accepted socket). Per-connection read/flush budget defaults to the 90 s E2E scale (it must outlast the client's legitimate write-delivery worst case — the D-38/D-39 client-outlasts-server rule).
- **HttpClient** — the SOCKET-branch client: `send(host, port, request)` is a REAL TCP exchange over `SocketHttpTransport` driving `HttpExchangeCore.readResponse` (plus `sendAsync` on a virtual thread). One request per connection — no pooling in this release.
- **HttpClientService** — the SERVICE-branch client: each `send` is a per-exchange connection (the DNS one-shot TCP fallback shape — a fresh non-blocking channel + `PipelineHttpTransport` registered under its own unique service name, the manager keys channels by name) driving the SAME `HttpExchangeCore.prepareRequest`/`readResponse`. Not retryable (a POST may have been delivered). Connect budget defaults to the 30 s D-38 scale (the async connect's dispatch rides the selector loop); read budget defaults to the socket branch's 30 s parity (the overall budget for the whole response read).
- **SocketHttpTransport** — the wire `HttpTransport` over a real socket; slice-honoring per-read timeouts; distinguishes quiet (timeout while open) from EOF (`hasReachedEof()`).
- **PipelineHttpTransport** — the service-branch wire `HttpTransport` over the manager's `DataChannel` (the production ring transport; protocol-sized initial ring for the short-lived per-exchange connections).
- **SimpleHttpContext** — self-contained `HttpContext` for exchanges (no-op attributes/scopes).

#### Exchange invariants (both branches)
- The client sets `Host`, `Connection: close`, and — when the body has no delimitation — `Content-Length` before sending (the shared `HttpExchangeCore.prepareRequest`): a body without a length is truncated at the header end by the server-side reader, and a length-less RESPONSE is only complete at EOF (the client's `Connection: close` request is what makes EOF the terminator).
- The read timeout is the budget for the WHOLE exchange (first byte, body, EOF wait) — enforced as an overall deadline in `readResponse`, not a per-read value. The service client's E2E/interop rigs ride the 90 s D-39 scale (the client-side detector must outlast the server's 90 s per-exchange worst case).
- The real forward path is verified in BOTH branches: socket — `HttpClientSocketTest` / `HttpServerHostTest` / `SocketHttpTransportTest` (loopback); service — `HttpServiceBranchE2ETest` (service client ↔ service server on the manager rig: GET, POST body, 400, 404, 500, the length-less EOF branch, concurrent exchanges, bounded connect failure, idle-exchange teardown) — and the `interop-web` group against nginx (socket client + the service client → nginx; the service server ← curl). New client/server behavior needs a test on the real path in the branch it touches — never an assertion on a stub.

## Feature Categories

| Category       | Purpose                                      |
|----------------|----------------------------------------------|
| CORE           | Request/response parsing, status codes        |
| TRANSFER       | Chunked transfer encoding, content-length     |
| CONTENT        | Content negotiation, media types, charset     |
| CACHING        | ETag, If-Modified-Since, 304 Not Modified     |
| CONNECTION     | Keep-alive, connection management             |
| ENTITY         | Entity body handling, byte ranges             |
| METADATA       | Date, Server, User-Agent headers              |
| SECURITY       | SSL/TLS, HSTS (RFC 6797)                     |
| WEBSOCKET      | WebSocket upgrade (RFC 6455)                  |
| STATIC         | Static file serving, directory listings       |
| HTTP2          | Feature category for HTTP/2-related features  |
| HTTP3          | Feature category for HTTP/3-related features  |
| CLUSTER        | Sticky sessions, cache coherence              |

## Standard Profiles

| Profile            | Description                                    |
|--------------------|------------------------------------------------|
| SERVER_MINIMAL     | Core + Transfer + Connection — bare-bones HTTP server |
| SERVER_STANDARD    | + Content + Caching + Entity + Metadata        |
| SERVER_FULL        | + Security + WebSocket + Static                |
| CLIENT_MINIMAL     | Core + Transfer — bare-bones HTTP client       |
| CLIENT_STANDARD    | + Content + Connection + Entity + Metadata     |
| CLIENT_FULL        | + Security + WebSocket                         |

## Key Design Decisions

- **SSL as DataFilter<ByteBuffer>** — SSL/TLS is implemented as `SslFilter extends AbstractDataFilter<ByteBuffer>` from the blocks framework, composable with other filters in the pipeline
- **HSTS (RFC 6797)** — Strict-Transport-Security header support for enforcing HTTPS connections
- **Feature pluggability** — features can be independently added, removed, or replaced without modifying core logic

## Stream-Oriented Codec Design (Accumulator Pattern)

ByteBuffer-based codecs (`ChunkedCodec`, `WebSocketFrameCodec`, `HttpProtocolCodec`) treat TCP input as a stream, not as message-aligned buffers. Each codec maintains an internal `ByteBuffer accumulator` that retains unconsumed bytes between calls. The pattern:

1. `combineWithAccumulator(newInput)` merges leftover bytes with new input
2. Parse as many complete protocol units as possible
3. Save remainder back into the accumulator
4. Return parsed units, or `null` if data is incomplete

This matches the `Http2FrameCodec` pattern from the http2 module. Streaming entry points: DP/DF `process()` (ChunkedCodec), `decodeFrames(ByteBuffer...)` (WebSocketFrameCodec), `parseRequestStreaming(ByteBuffer)` / `parseResponseStreaming(ByteBuffer)` (HttpProtocolCodec).

## Dependencies

- **blocks** — core DP/DF data processing framework
- **service** — service lifecycle, scoped contexts, dual API support

## Dual API Convention

- **Sync procedural**: `handle(ctx, request)` returns `HttpResponse` (`HttpRequestHandler` / `HttpService` — sync-only in this module; async wrappers live in dependent modules, e.g. web-services `AsyncWebService`)
- **Functional**: lambda-friendly builders and pipeline composition

## Package Structure

```
ssg.legoflow.http/
  core/           — request, response, status codes, method
  header/         — HTTP header parsing and representation
  transfer/       — chunked encoding, content-length
  content/        — content negotiation, media types, charset
  caching/        — ETag, conditional requests, 304
  connection/     — keep-alive, connection management
  websocket/      — WebSocket frames, handshake, session
  security/       — SSL/TLS, HSTS, SecurityExtension
  staticcontent/  — static file serving, directory listings
  feature/        — HttpFeature, HttpFeatureCategory, HttpFeatureSet, HttpFeatureRegistry
  config/         — ServerConfig, ClientConfig, HttpConfig, StandardProfiles, FeatureConfigurer
  server/         — HTTP server implementation, HttpRouter
  client/         — HTTP client implementation, HttpClientBuilder
  cluster/        — sticky sessions, cache coherence features
  transport/      — HttpTransport, InMemoryHttpTransport, PipelineHttpTransport
```

Demo applications (servers, clients, multi-component, `DemoHttpAll`) live in the top-level `demos` module (`ssg.legoflow.http.demo`), not in this module.

## Testing

- **Framework**: JUnit 5 + AssertJ
- **No Mockito**: use `DefaultContext` from blocks for test contexts
- Test demos progress from simplest to complex, covering common and specific usage variants
