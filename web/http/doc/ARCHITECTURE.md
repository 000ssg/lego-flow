# HTTP Module — Architecture

## Module Purpose

The http module provides a complete HTTP/1.1 implementation (RFC 2616) for the Lego Flow framework. It builds on the blocks DP/DF model and the service lifecycle framework to deliver a feature-pluggable HTTP server and client with SSL/TLS, WebSocket upgrade, static content, caching, and content negotiation.

## Feature System Architecture

### HttpFeature

A pluggable unit of HTTP functionality. Each feature implements request/response processing hooks and belongs to exactly one category.

### HttpFeatureCategory

Enumeration of feature categories: CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA, SECURITY, WEBSOCKET, STATIC, HTTP2, HTTP3, CLUSTER. Categories provide logical grouping and enable selective composition.

### HttpFeatureSet

Ordered collection of features assembled for a specific configuration. Features execute in category order during request/response processing. Created via the `StandardProfiles` factory methods or composed with `add()`/`remove()`.

### HttpFeatureRegistry

Central registry of available features. Resolves feature categories to concrete implementations, enabling custom feature substitution.

## Package Structure

```
ssg.legoflow.http/
  core/            — HttpRequest, HttpResponse, HttpMethod, HttpStatus, HttpVersion, HttpHeaders, HttpContext, HttpService, HttpProtocolCodec, HttpRequestHandler, HttpConstants
  header/          — MediaType, ContentEncoding, EntityTag, QualityValue, TransferEncoding, RangeUnit, LanguageTag, ProductToken
  transfer/        — ChunkedCodec, ContentEncodingCodec, FixedLengthCodec, ByteRangeHandler
  content/         — ContentNegotiator, ContentTypeResolver, MediaTypeRegistry
  caching/         — CacheControl, CachePolicy, CacheValidator, ResponseCache, InMemoryResponseCache
  connection/      — ConnectionManager, ConnectionConfig, UpgradeHandler
  websocket/       — WebSocketFrameCodec, WebSocketHandshake, WebSocketSession
  security/        — SslFilter, SslConfig, SslHandshakeHandler, HstsPolicy, SecurityExtension, AppSecurityExtension
  staticcontent/   — ContentResolver, ClasspathContentResolver, DirectoryContentResolver, StaticContentHandler, StaticContentConfig
  feature/         — HttpFeature, HttpFeatureCategory, HttpFeatureSet, HttpFeatureRegistry
  config/          — ServerConfig, ClientConfig, HttpConfig, StandardProfiles, FeatureConfigurer
  server/          — HttpServer, HttpRouter, HttpServerHost, SimpleHttpContext, request dispatching
  client/          — HttpClient, HttpClientBuilder, request sending, response handling
  cluster/         — StickySessionFeature, CacheCoherenceFeature
  transport/       — HttpTransport, InMemoryHttpTransport, PipelineHttpTransport, SocketHttpTransport
```

Demo applications live in the top-level `demos` module (`ssg.legoflow.http.demo`), not in this module.

## Data Flow — HTTP Request Lifecycle

### Server-Side Request Processing

```mermaid
graph TD
    TCP1["TCP bytes"] --> SSL1["DF&lt;ByteBuffer&gt; — SslFilter (optional)"]
    SSL1 --> Parse["DF&lt;ByteBuffer&gt; — request parsing"]
    Parse --> Req["HttpRequest"]
    Req --> FeatIn["Feature pipeline:<br/>CORE → TRANSFER → CONTENT → ... → STATIC"]
    FeatIn --> Router["HttpRouter<br/>(path + method + content-type matching)"]
    Router --> Handler["HttpService handler"]
    Handler --> Resp["HttpResponse"]
    Resp --> FeatOut["Feature pipeline (reverse):<br/>STATIC → ... → CONTENT → TRANSFER → CORE"]
    FeatOut --> Ser["DF&lt;ByteBuffer&gt; — response serialization"]
    Ser --> SSL2["DF&lt;ByteBuffer&gt; — SslFilter (optional)"]
    SSL2 --> TCP2["TCP bytes"]
```

### Client-Side Request Processing

```mermaid
graph TD
    Req["HttpRequest"] --> FeatOut["Feature pipeline:<br/>CORE → TRANSFER → CONTENT → ..."]
    FeatOut --> Ser["DF&lt;ByteBuffer&gt; — request serialization"]
    Ser --> SSL1["DF&lt;ByteBuffer&gt; — SslFilter (optional)"]
    SSL1 --> TCP1["TCP bytes"]
    TCP1 --> Net["... network ..."]
    Net --> TCP2["TCP bytes"]
    TCP2 --> SSL2["DF&lt;ByteBuffer&gt; — SslFilter (optional)"]
    SSL2 --> Parse["DF&lt;ByteBuffer&gt; — response parsing"]
    Parse --> FeatIn["Feature pipeline (reverse)"]
    FeatIn --> Resp["HttpResponse"]
```

## Transport Wiring — Both Branches, One Core

The protocol core is transport-agnostic: the branch-neutral
**`HttpExchangeCore`** (`core/`) holds the exchange logic both branches
drive — `prepareRequest` (the client's `Host` / `Content-Length` /
`Connection: close` discipline), `readRequest` (headers + the
Content-Length body, 1 MiB cap), `writeResponse`, `readResponse`
(the overall-deadline response read, typed on the service module's
`ByteTransport` SPI), and `serveExchange` (the per-connection
read → parse → dispatch → write loop). This is the D-14 "both branches,
one core" decision the DNS module made: only the byte source/sink may
differ per branch; a protocol-core fork per branch is forbidden.

### Socket branch

- **`SocketHttpTransport`** (`transport/`) — the wire implementation of
  the `HttpTransport` SPI over a real TCP socket. It honors the
  requested per-read timeout slice by adjusting `SO_TIMEOUT` before
  each read (slice-honoring), and distinguishes a quiet read (timed out
  while open — `isOpen()` stays true) from a peer close
  (`hasReachedEof()`).
- **`HttpServerHost`** (`server/`) — the socket-bound server: accept
  loop on virtual threads driving `HttpExchangeCore.serveExchange` over
  raw socket streams, dispatch to any `HttpRequestHandler` (an
  `HttpRouter`, an auth middleware, a lambda), `Connection: close` per
  connection. The same proven shape as the UPnP device HTTP host and
  the http-proxy `ForwardProxyServer`.
- **`HttpClient.send(host, port, request)`** — the real client
  exchange: the shared `prepareRequest` discipline, then the shared
  `readResponse` over the socket transport. One request per connection
  — no pooling in this release. The `ClientConfig` read timeout is the
  budget for the WHOLE exchange (first byte, body, EOF wait), not a
  per-read value.

### Service branch (DP/DF/service)

- **`PipelineHttpTransport`** (`transport/`) — the wire implementation
  of the `HttpTransport` SPI over the channel manager's `DataChannel`
  (the production ring transport; one per connection/exchange,
  protocol-sized initial ring for the short-lived connections).
- **`HttpServerService`** / **`HttpServerChannelHandler`** (`server/`)
  — the service-bound server: a non-blocking `ServerSocketChannel`
  registered with the channel manager (driven by its selector); each
  accepted connection gets a per-connection `PipelineHttpTransport`
  (created idempotently from BOTH `onConnect` and the first `onRead` —
  the manager's accept path is not ordered with the first read, D-16)
  exposed through a stream view to the SAME `serveExchange`. The
  exchange runs on a virtual thread per connection (the sync-primary
  design: the blocking stream reads park in the transport's ring while
  the selector feeds it). Teardown is the D-12 flush-before-close
  order: drain the response into the wire while the channel→transport
  map entry still exists, remove the entry, close the transport, and
  close the accepted socket deterministically (one request per
  connection ends with the server closing). The per-connection
  read/flush budget rides the 90 s E2E scale: it must outlast the
  client's legitimate write-delivery worst case and the writable-event
  drain starving under the documented whole-JVM stall regime
  (D-38/D-39, the DNS one-shot + db/mail precedent).
- **`HttpClientService`** (`client/`) — the service client: each
  `send` is a per-exchange connection — a fresh non-blocking channel +
  `PipelineHttpTransport` registered with the manager under its own
  unique service name (the manager keys channels by name; same-named
  concurrent services cross-wire their pipelines) — driving the SAME
  `prepareRequest` / `readResponse`. One request per connection mirrors
  the socket branch's per-`send` fresh socket; the connection lifecycle
  is the DNS one-shot TCP fallback shape (the manager's load-tolerance
  history proved it under the 3000-exchange loop). Unlike the socket
  branch this method is NOT retryable: a request (e.g. POST) may have
  been delivered. The connect budget rides the 30 s D-38 scale (the
  async connect's `onConnect` dispatch rides the selector loop); a
  refused port fails fast through the manager's EOF path with the
  cause. The read budget is the whole-response-read deadline (the
  socket branch's 30 s parity as the API default; the E2E/interop rigs
  ride the 90 s D-39 scale — the client-side detector must outlast the
  server's 90 s per-exchange worst case).

### Invariants (both branches)

- A response WITHOUT a `Content-Length` is only complete at EOF — a
  keep-alive server that answered length-less would be indistinguishable
  from a slow one; the client's `Connection: close` request removes that
  ambiguity. On the service branch the EOF is the handler's
  `markEof` latch (the peer close is a normal exchange terminator).
- The server-side request reader truncates a body at the header end when
  no `Content-Length` is present — which is why the client sets it.
- `SimpleHttpContext` is a self-contained `HttpContext` (no-op
  attributes/scopes): an exchange has no enclosing service
  context, and handlers must keep request state in the message itself.

## SSL as DataFilter Pattern

SSL/TLS is implemented as `SslFilter extends AbstractDataFilter<ByteBuffer>`, positioned at the remote byte boundary in the DP filter chain. This design:

- Reuses the blocks framework's filter composition — SSL is just another filter
- Allows stacking with other byte-level filters (compression, logging)
- Keeps the HTTP layer unaware of encryption — features process plaintext messages
- Enables optional SSL — omit the filter for plain HTTP

## Standard Profiles Design

Profiles are `HttpFeatureSet` values returned by the `StandardProfiles` factory methods, bundling feature categories for common use cases:

```
SERVER_MINIMAL   = [CORE, TRANSFER, CONNECTION]
SERVER_STANDARD  = [CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA]
SERVER_FULL      = [CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY,
                    METADATA, SECURITY, WEBSOCKET, STATIC]

CLIENT_MINIMAL   = [CORE, TRANSFER]
CLIENT_STANDARD  = [CORE, TRANSFER, CONTENT, CONNECTION, ENTITY, METADATA]
CLIENT_FULL      = [CORE, TRANSFER, CONTENT, CONNECTION, ENTITY,
                    METADATA, SECURITY, WEBSOCKET]
```

Profiles can be extended: start from a profile and add/remove features with `HttpFeatureSet.add()` / `remove()`.

## Content Negotiation with Q-Factor

Content negotiation follows RFC 2616 Section 12:

1. Parse Accept, Accept-Charset, Accept-Encoding, Accept-Language headers
2. Extract q-factor weights (0.0 to 1.0, default 1.0)
3. Match available representations against client preferences
4. Select best match by highest q-factor, with specificity as tiebreaker
5. Return 406 Not Acceptable if no match found

## Caching Strategy

### ETag-Based

- Server generates ETag from content hash or version
- Client sends `If-None-Match: <etag>` on subsequent requests
- Server responds 304 Not Modified if ETag matches

### Time-Based

- Server sends `Last-Modified` header
- Client sends `If-Modified-Since: <date>` on subsequent requests
- Server responds 304 Not Modified if resource unchanged

### Cache-Control

- `Cache-Control` header directives: max-age, no-cache, no-store, must-revalidate
- Applied by the CACHING feature category in the pipeline

## Default Gzip Compression

`HttpServer` has `compressionEnabled = true` by default. When a client sends `Accept-Encoding: gzip` in the request, the server automatically applies gzip encoding to the response body via `ContentEncodingCodec` in the TRANSFER feature category. No explicit configuration is required — compression is transparent to `HttpService` handlers and is disabled only when the client omits `Accept-Encoding: gzip` or when `setCompressionEnabled(false)` is called on the `HttpServer`.

## Extension Points

### SecurityExtension

Interface for custom security processing beyond SSL/TLS. Invoked by the SECURITY feature during request handling. Implementations can perform authentication, authorization, and security header injection.

### AppSecurityExtension

Application-level security extension for custom business logic. Allows application-specific security rules (API keys, tokens, rate limiting) to integrate with the HTTP feature pipeline.

### Custom Features

New `HttpFeature` implementations can be registered with `HttpFeatureRegistry` to extend or replace standard behavior within any category.

## Demo Architecture

Demos live in the top-level `demos` module (`ssg.legoflow.http.demo`, plus `DemoHttpAll`) and are organized into three sub-packages reflecting progressive complexity:

| Sub-package | Demos | Purpose |
|---|---|---|
| `demo/server/` | MinimalServer, StaticFileServer, UserManagementServer, SecureServer, WebSocketServer, CachingServer, FullFeaturedServer | Server-side feature combinations from bare-bones to all categories |
| `demo/client/` | MinimalClient, AdaptiveClient, RangeClient, SecureClient, WebSocketClient | Client-side feature patterns including adaptive profile switching |
| `demo/multi/` | MultiServerDemo, ClientServerPairDemo, LoadBalancedDemo | Multi-component scenarios: dual servers, matched pairs, load balancing |

**AdaptiveClient** demonstrates client-side adaptation to server capabilities through content negotiation headers (`Accept`, `Accept-Encoding`, `Accept-Charset`) applied per request, built on the `HttpClientBuilder` profile shortcuts (`new HttpClientBuilder().standard().build()`).

**LoadBalancedDemo** composes multiple `HttpServer` instances behind a routing layer implemented at demo level (no dedicated `LoadBalancer` infrastructure class). This validates that the router/config API supports multi-server deployment scenarios with the existing abstractions.

## Stream-Oriented Codec Design

### Problem

TCP delivers an arbitrary byte stream, not message-aligned buffers. A single `read()` may return half a chunk, two and a half WebSocket frames, or an HTTP header split across multiple reads. Codecs that assume complete protocol units in each input buffer will either throw exceptions or silently corrupt data when faced with partial reads.

### Pattern: Internal Accumulator

All ByteBuffer-based codecs in the HTTP module follow the same accumulator pattern (shared with `Http2FrameCodec` in the http2 module):

```mermaid
graph TD
  A["Codec<br/>(ChunkedCodec / WebSocketFrameCodec / HttpProtocolCodec)"] --> B["ByteBuffer accumulator<br/>(leftover from previous call)"]
  B --> C["combineWithAccumulator(newInput)<br/>(accumulator bytes + new bytes)"]
  C --> D["Parse complete protocol units<br/>(chunks / frames / HTTP messages)"]
  D --> E["Save remainder back into accumulator"]
  E --> F["Return parsed units<br/>(or null if incomplete)"]
```

Each codec provides three accumulator-related members:

| Member | Purpose |
|--------|---------|
| `ByteBuffer accumulator` | Holds unconsumed bytes between calls |
| `combineWithAccumulator(ByteBuffer)` | Merges accumulator with new input into a single buffer |
| `hasBufferedData()` | Returns `true` if the accumulator contains unconsumed bytes |

### Codecs Using This Pattern

| Codec | Protocol Unit | Streaming Entry Point |
|-------|---------------|----------------------|
| `ChunkedCodec` | Individual transfer-encoding chunks | DP/DF `process()` (DECODE mode) |
| `WebSocketFrameCodec` | WebSocket frames | `decodeFrames(ByteBuffer...)` |
| `HttpProtocolCodec` | Complete HTTP request/response | `parseRequestStreaming(ByteBuffer)` / `parseResponseStreaming(ByteBuffer)` |
| `Http2FrameCodec` (http2 module) | HTTP/2 frames | Reference implementation |

### Null-Return Convention

Streaming parse methods return `null` when insufficient data is available to assemble a complete protocol unit. This allows a simple caller loop:

1. Read bytes from socket into a `ByteBuffer`
2. Call the codec's streaming parse method
3. If result is non-null, process the parsed unit
4. Repeat

No exceptions are thrown for incomplete data — the streaming parse methods return `null` for partial protocol units.

### Backward Compatibility

Existing non-streaming methods (`parseRequest()`, `parseResponse()`, `decodeFrame()`, `decodeChunks()`) retain their original signatures and behavior. The streaming methods are additions that use the internal accumulator; the original methods continue to work for callers that provide complete input buffers.

---

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../../../doc/ARCHITECTURE.md) | [Root README](../../../README.md)
