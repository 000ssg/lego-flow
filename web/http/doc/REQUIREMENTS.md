# HTTP Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: June 16, 2026
- **Purpose**: Full HTTP/1.1 (RFC 2616) implementation with pluggable feature system

---

## Initial Commit — HTTP Module Implementation

### Original Request

> "Implement a full HTTP/1.1 module with a pluggable feature system for the Lego Flow framework. The module should comply with RFC 2616, support SSL/TLS as a DataFilter, provide WebSocket upgrade capability, serve static content, handle content negotiation, caching, and byte ranges. Features should be organized into categories with standard profiles for common server and client configurations."

### Reformulated Requirements

1. Full RFC 2616 HTTP/1.1 compliance — request/response parsing, all standard methods and status codes
2. Pluggable feature system with categorized features (CORE, TRANSFER, CONTENT, CACHING, CONNECTION, ENTITY, METADATA, SECURITY, WEBSOCKET, STATIC)
3. SSL/TLS implemented as `DataFilter<byte[]>` from the blocks framework, composable in the filter pipeline
4. Standard profiles for server (MINIMAL, STANDARD, FULL) and client (MINIMAL, STANDARD, FULL)
5. WebSocket upgrade handshake support (RFC 6455)
6. Static content serving with directory listings
7. Content negotiation with q-factor weighting for Accept, Accept-Charset, Accept-Encoding, Accept-Language
8. Caching support: ETag generation, If-Modified-Since, If-None-Match, 304 Not Modified responses
9. Byte range request handling (Range, Content-Range headers)
10. HSTS support (RFC 6797) — Strict-Transport-Security header
11. Dual API: sync + async, procedural + functional (following service module convention)
12. Build on blocks (DP/DF) and service (lifecycle, scoped contexts) modules

### Final Design Decisions

- **Feature system with categories**: each feature belongs to exactly one `HttpFeatureCategory`, enabling selective composition without tight coupling between unrelated concerns
- **Standard profiles**: predefined `HttpFeatureSet` constants (SERVER_MINIMAL/STANDARD/FULL, CLIENT_MINIMAL/STANDARD/FULL) covering common use cases while allowing customization
- **SSL as DataFilter**: SSL/TLS wraps the byte stream at the remote boundary, consistent with the blocks framework's filter chain pattern — no special-case SSL handling in the HTTP layer
- **HSTS support**: Strict-Transport-Security header processing as part of the SECURITY feature category
- **SecurityExtension / AppSecurityExtension**: extension points for custom security logic beyond SSL/TLS

### Implementation Details

- **64+ source files** across 14 packages (core, header, transfer, content, caching, connection, websocket, security, staticcontent, feature, config, server, client, demo)
- All 10 feature categories fully implemented
- Server and client implementations with builder pattern and feature set configuration
- HTTP request routing by path, method, and content type
- Content negotiation with q-factor parsing and best-match selection
- ETag-based and time-based conditional request handling
- Byte range request support with multipart/byteranges for multiple ranges

### Test Coverage

- **226 tests** — all passing
- Unit tests for core message types, headers, and feature components
- Integration tests for server/client communication
- Demo functional tests covering minimal through full feature sets

---

## Commit: Demo Expansion — Remaining Demo Sources and Tests (2026-06-16)

### Original Request
> "Single commit adding remaining demo sources and tests across all 4 modules. HTTP: 11 new demo source files + 18 new test files, test count up from 231 to 378. Server demos: SecureServer, WebSocketServer, CachingServer, FullFeaturedServer. Client demos: AdaptiveClient, RangeClient, SecureClient, WebSocketClient. Multi demos: MultiServerDemo, ClientServerPairDemo, LoadBalancedDemo. New unit tests: FeatureConfigurerTest, UpgradeHandlerTest, SslFilterTest, SslHandshakeHandlerTest, StaticContentHandlerTest, DirectoryContentResolverTest, HttpClientTest, HttpServerTest, FixedLengthCodecTest, WebSocketSessionTest, ProductTokenTest. New demo tests: StaticContentDemoTest, ChunkedTransferDemoTest, ByteRangeDemoTest, KeepAliveDemoTest, SecureServerDemoTest, MultiServerDemoTest, ClientAdaptationDemoTest."

### Reformulated Requirements

1. **Server demo expansion** — four new server demo implementations covering security (SecureServer with SSL + HSTS), WebSocket upgrade (WebSocketServer), response caching (CachingServer), and all-feature-categories combined (FullFeaturedServer)
2. **Client demo expansion** — four new client demo implementations covering adaptive feature negotiation (AdaptiveClient), byte range requests (RangeClient), SSL/TLS client (SecureClient), and WebSocket client (WebSocketClient)
3. **Multi-component demos** — three demos showing server-client interaction: dual-server configuration (MultiServerDemo), matched client/server pair exercising full round-trip (ClientServerPairDemo), and load-balanced multi-server setup (LoadBalancedDemo)
4. **Feature unit tests** — eleven new unit test classes covering `FeatureConfigurer`, `UpgradeHandler`, `SslDataFilter` (SslFilterTest), SSL handshake handler, static content handler, directory content resolver, `HttpClient`, `HttpServer`, fixed-length codec, `WebSocketSession`, and `ProductToken`
5. **Demo functional tests** — seven new demo test classes: `StaticContentDemoTest`, `ChunkedTransferDemoTest`, `ByteRangeDemoTest`, `KeepAliveDemoTest`, `SecureServerDemoTest`, `MultiServerDemoTest`, `ClientAdaptationDemoTest`

### Final Design Decisions

- **Server demos** grouped in `demo/server/`, client demos in `demo/client/`, multi-component demos in `demo/multi/` — mirrors the established demo progression (simple → complex)
- **AdaptiveClient** demonstrates runtime profile switching (MINIMAL → STANDARD → FULL) based on server capability signals — highlights the feature set composability
- **LoadBalancedDemo** uses multiple `HttpServer` instances with a routing layer at the demo level; no new infrastructure class required
- **Unit tests for SSL components** use JDK `SSLEngine` mocks/stubs rather than real certificates, keeping tests fast and self-contained
- `HttpClientTest` and `HttpServerTest` are integration-style unit tests exercising builder construction, feature set validation, and basic request/response round-trips without network I/O

### Implementation Details

- **11 new demo source files** across `demo/server/`, `demo/client/`, `demo/multi/` packages
- **18 new test files**: 11 unit tests + 7 demo functional tests
- No new production packages — all additions fit existing package layout

### Test Coverage

- **New unit tests**: `FeatureConfigurerTest`, `UpgradeHandlerTest`, `SslFilterTest`, `SslHandshakeHandlerTest`, `StaticContentHandlerTest`, `DirectoryContentResolverTest`, `HttpClientTest`, `HttpServerTest`, `FixedLengthCodecTest`, `WebSocketSessionTest`, `ProductTokenTest`
- **New demo tests**: `StaticContentDemoTest`, `ChunkedTransferDemoTest`, `ByteRangeDemoTest`, `KeepAliveDemoTest`, `SecureServerDemoTest`, `MultiServerDemoTest`, `ClientAdaptationDemoTest`
- **Total: 378 HTTP tests (764 total project)**

---

## Commit: `TBD` — Stream-Oriented ByteBuffer Codec Fixes (2026-07-06)

### Original Request

> "Audit and fix ByteBuffer-based codecs in the HTTP module to correctly handle data split across multiple TCP reads. ByteBuffer flow should be treated as a stream: codecs must accumulate partial data internally, parse complete units when available, and save any remainder for the next call. Follow the pattern already established by Http2FrameCodec (accumulate, parse complete units, save remainder)."

### Reformulated Requirements

1. **ChunkedCodec** must accumulate partial chunk data across calls — emit individual chunks only when complete, buffer the remainder for the next `decodeChunks()` invocation
2. **WebSocketFrameCodec** must accumulate partial frame data across calls — return `null` on insufficient data instead of throwing `ArrayIndexOutOfBoundsException`, provide a new `decodeFrames(ByteBuffer...)` entry point for stream-oriented multi-frame decoding
3. **HttpProtocolCodec** must accumulate partial request/response data across calls — new `parseRequestStreaming(ByteBuffer)` and `parseResponseStreaming(ByteBuffer)` methods that return `null` until a complete message is accumulated; `findHeaderEnd()` returns -1 when delimiter not found
4. All three codecs must follow the same internal pattern: `ByteBuffer accumulator` field, `combineWithAccumulator()` helper, `hasBufferedData()` query method
5. Backward compatibility preserved — existing `parseRequest()`, `parseResponse()`, `decodeFrame()`, and `decodeChunks()` signatures remain unchanged

### Final Design Decisions

- **Accumulator pattern**: each codec holds a `ByteBuffer accumulator` field that retains unconsumed bytes between calls. `combineWithAccumulator()` merges the accumulator with new input; after parsing, any leftover is compacted back into the accumulator. This matches the established `Http2FrameCodec` design in the http2 module.
- **Stream semantics for ByteBuffer flow**: TCP delivers an arbitrary byte stream, not message-aligned buffers. Codecs are the layer responsible for reassembling protocol units from that stream. Callers no longer need to pre-assemble complete chunks, frames, or HTTP messages before invoking the codec.
- **Null-return convention**: streaming parse methods return `null` when insufficient data is available, rather than throwing exceptions. This lets callers simply loop: read from socket, call codec, act on non-null results.
- **No new public types**: all changes are internal to existing codec classes. The new streaming methods are additions, not replacements.

### Implementation Details

- **ChunkedCodec.java**: added `ByteBuffer accumulator`, `combineWithAccumulator()`, `hasBufferedData()`. Rewrote `decodeChunks()` to emit individual chunks as they become complete, saving partial chunk data for the next call.
- **WebSocketFrameCodec.java**: added `ByteBuffer accumulator`, `combineWithAccumulator()`, `hasBufferedData()`, new `decodeFrames(ByteBuffer...)` for stream-oriented multi-frame decoding. Fixed `decodeFrame()` to return `null` on insufficient data instead of throwing `ArrayIndexOutOfBoundsException`.
- **HttpProtocolCodec.java**: added `ByteBuffer accumulator`, `combineWithAccumulator()`, `hasBufferedData()`. Added `parseRequestStreaming(ByteBuffer)` and `parseResponseStreaming(ByteBuffer)` that return `null` until a complete message is accumulated. Changed `findHeaderEnd()` to return -1 when header delimiter not found. Backward compatibility preserved for existing `parseRequest()` / `parseResponse()`.

### Test Coverage

- **0 new tests added** — existing 542 tests verify backward compatibility of all modified codecs
- **Total: 542 HTTP tests**

### Cost Estimate

| Metric | Value |
|--------|-------|
| Background agents | 1 (HTTP codec fix) |
| Agent tokens | ~45K |
| Agent tool calls | ~20 |
| Agent wall time | ~3 min |
| Files created/modified | 3 |
| Lines added/removed | +458 / -20 |
| Tests added | 0 (total: 542) |

---

## Commit: (planned) — HTTP Sticky Sessions + Consistent Hashing (Phase 6)

### Original Request
> "investigate cluster-related protocols and choose most popular for each cluster functionality (sharing state, workload balancing, discovery, optimized processing). Cover generic networking as well as HTTP-related activities (supporting web servers cluster). Create plan with reasonable split into phases."

### Reformulated Requirements
1. Define `StickySessionRouter` — routes HTTP requests to nodes based on session cookie
2. Define `SessionCookieBuilder` — generates and parses `X-Legoflow-Session` cookies
3. Define `SessionAffinityConfig` — configuration for sticky session behavior (TTL, cookie name, hash keys)
4. Define `StickySessionHasher` — extracts session key from request (cookie, header, or source IP)
5. Define `StickySessionFeature` — composable feature for HTTP servers in a cluster
6. Router must handle node failure by issuing new session cookie to remaining node
7. Cookie TTL must be configurable with automatic expiration handling
8. Integration with `ConsistentHashRing` from cluster core for deterministic routing

### Final Design Decisions
- **Package:** `ssg.legoflow.http.cluster` (extension to existing HTTP module)
- **Dependencies:** `network/cluster/core` for `ClusterNode`, `ConsistentHashRing`
- **Cookie name:** `X-Legoflow-Session` (custom header-based approach)
- **Hash key priority:** cookie → header → source IP (fallback chain)
- **TTL handling:** cookies carry expiration; expired sessions trigger re-routing
- **No external dependencies** — pure HTTP sticky session logic

### Implementation Details
- `StickySessionRouter.java` — routes requests using session affinity
- `SessionCookieBuilder.java` — creates and parses session cookies
- `SessionAffinityConfig.java` — TTL, cookie name, fallback strategy
- `StickySessionHasher.java` — key extraction from various request attributes
- `StickySessionFeature.java` — HTTP server feature for sticky sessions
- `ResponseCache.java` — modified to support cache operations needed by coherence

### Test Coverage
| Test Class | Coverage |
|-----------|----------|
| `StickySessionRouterTest` | Routing with cookies, header fallback, IP fallback, node failure |
| `SessionCookieBuilderTest` | Cookie generation, parsing, TTL handling, edge cases |
| `SessionAffinityConfigTest` | Builder, defaults, validation |
| `StickySessionHasherTest` | Cookie extraction, header extraction, IP fallback |
| `StickySessionFeatureTest` | Server-side feature integration |
| **Tests added**: 5 |

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~10000 |
| Agent tool calls | ~18 |
| Agent wall time | ~25 min |
| Files created/modified | 12 |
| Lines added/removed | +600 / -2 |
| Tests added | 5 |

---

## Commit: (planned) — HTTP Cache Coherence (Phase 7)

### Original Request
> "investigate cluster-related protocols and choose most popular for each cluster functionality. Cover generic networking as well as HTTP-related activities (supporting web servers cluster). Create plan with reasonable split into phases."

### Reformulated Requirements
1. Define `CacheCoherenceFeature` — server-side cache coherence for web server clusters
2. Define `HttpCacheInvalidator` — publishes invalidation events on content change
3. Define `CacheCoherenceConfig` — configuration for invalidation scope and propagation
4. When a node processes a write (PUT/POST/DELETE), publish invalidation to peers
5. Receiving nodes invalidate matching cache entries based on configured scope
6. Support PREFIX scope (invalidate all matching paths) and EXACT scope (invalidate specific path)
7. Integration with NATS or gRPC bus for cross-node propagation

### Final Design Decisions
- **Package:** `ssg.legoflow.http.cluster` (shared with Phase 6)
- **Dependencies:** `network/cluster/core`, messaging bus (NATS or gRPC)
- **Scope:** PREFIX (default) invalidates all paths matching the prefix
- **Event format:** `CacheInvalidationEvent` with source node, paths list
- **Async propagation:** invalidation events published asynchronously

### Implementation Details
- `CacheCoherenceFeature.java` — handles write→invalidate publish cycle
- `HttpCacheInvalidator.java` — creates and broadcasts invalidation events
- `CacheCoherenceConfig.java` — scope, TTL, bus configuration

### Test Coverage
| Test Class | Coverage |
|-----------|----------|
| `CacheCoherenceConfigTest` | Builder, defaults, validation, scope enum |
| `CacheCoherenceFeatureTest` | Write detection, publish, receive, local invalidation |
| `HttpCacheInvalidatorTest` | Event creation, path matching, broadcast |
| **Tests added**: 3 |

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~6000 |
| Agent tool calls | ~12 |
| Agent wall time | ~15 min |
| Files created/modified | 6 |
| Lines added/removed | +350 / -1 |
| Tests added | 3 |

---

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — `HttpFeatureSet` is a mutable collection (extended in place via `add()`/`remove()`, which return `this`); the Feature Categories table gained HTTP2/HTTP3 (the enum has 13 values incl. CLUSTER); "SSL as DataFilter" restated to `SslFilter extends AbstractDataFilter<ByteBuffer>`; the Dual API bullet dropped the nonexistent async procedural wrapper (sync-only in this module — async wrappers live in dependent modules).
- `doc/ARCHITECTURE.md` — the category enumeration now lists STATIC, HTTP2, HTTP3, CLUSTER.

## 2026-12-24: Socket wiring — the real client transport, the socket-bound server host, and the http-auth coupling

**Discovery (the "assumed, not verified" shape)**: `HttpClient.send(HttpRequest)`
was a stub returning a canned 200 — the lego HTTP client had never touched
a wire, `HttpClientTest.testClientSendReturnsOk` ASSERTED the fake, and the
`interop-web` `HttpInteropTest` (tagged for CI) was green solely because of
the stub. There was also no socket-bound server host in this module (the
http-proxy `ForwardProxyServer` and the UPnP device host each had built
their own). The http-auth add-on (AuthMiddleware + BasicAuthScheme) was
verified only in-memory.

**Implementation** (interops-ext #28):
- `SocketHttpTransport` (`transport/`) — the wire `HttpTransport` over a
  real `java.net.Socket`: slice-honoring per-read timeouts (SO_TIMEOUT set
  to the requested slice per call), quiet-read vs EOF distinguished via
  `isOpen()` / `hasReachedEof()`, 64 KiB read chunks.
- `HttpClient` — `send(host, port, request)` now performs a REAL TCP
  exchange: origin-form serialization, client-set `Host`, `Connection:
  close`, and `Content-Length` (a request body without a delimitation is
  truncated at the header end by the server-side reader — caught live by
  the first POST round-trip test). The response is read with the
  streaming parser; complete at Content-Length, or at EOF for length-less
  responses (the client requests a close, so the server must close after
  the body). The `ClientConfig` read timeout (30 s default, the D-38
  scale) is the budget for the WHOLE exchange (first byte, body, EOF
  wait) enforced as an overall deadline; connect timeout 10 s default.
  `sendAsync` runs the exchange on a virtual thread.
- `HttpServerHost` (`server/`) — the socket-bound server for ANY
  `HttpRequestHandler` (router / middleware / lambda): accept loop on
  virtual threads, `HttpProtocolCodec` parsing, 1 MiB request cap,
  `Connection: close` per connection, configurable read timeout on every
  client socket, `HttpServerHost.of(addr, port, router)` adapter.
  `SimpleHttpContext` — self-contained `HttpContext` (no-op
  attributes/scopes) for socket exchanges.
- **Tests** (29 new, 1 stub-assertion removed; 627 total):
  `SocketHttpTransportTest` (6 — raw loopback peer: round-trip,
  quiet-vs-EOF, connect failure, close idempotency, 200 KiB send across
  the chunk boundary), `HttpServerHostTest` (8 — RAW socket client: 200
  + CL + close semantics, POST body delivery, handler 500, garbage 400,
  router adapter, 8 concurrent requests, restart), `HttpClientSocketTest`
  (8 — lego client over the wire: GET/POST/404, Host+Connection header
  proof (lowercase names are legal per RFC 7230 §3.2), length-less
  read-to-EOF, stalled-server timeout, connect-refused fast fail,
  sendAsync).
- **Interop** (interop-web): `HttpInteropTest` rewritten to the real
  client → nginx (GET /, /api/data JSON, /echo origin-form, 404,
  sendAsync); NEW `HttpAuthInteropTest` (7) in BOTH roles — server:
  lego `HttpServerHost` + `AuthMiddleware` + `BasicAuthScheme` driven by
  curl (401 + `WWW-Authenticate: Basic` challenge, authenticated 200,
  wrong password 401, excluded `/public` bypass); client: lego
  `HttpClient` presenting `Authorization: Basic` (via
  `BasicAuthScheme.encodeCredentials`) to nginx `auth_basic` (401
  challenge, 200, wrong password 401). Group result: 25/25 in two
  genuine `--rerun-tasks` runs. The nginx fixture gained a `/protected`
  endpoint — serving it from a STATIC FILE (`alias`), because a
  `return`-based location runs in the rewrite phase, which PRECEDES the
  `auth_basic` preaccess phase and silently skips authentication (caught
  live: 200 without credentials on the first probe), and the catch-all
  `location /` narrowed to an exact match so the 404 negative path can
  fire. Committed fixtures: `docker/htpasswd` (APR1-MD5, generated with
  `openssl passwd -apr1`), `docker/protected.txt`.
- **Demo coupling** (user directive: the http-proxy/http-auth add-ons
  extend the http core — demo the coupling on real sockets):
  `demos` `multi/AuthenticatedClientServerDemo` — lego client ↔
  lego-authed server (401 challenge / 200 / wrong 401 / excluded 200)
  and lego client → lego `ForwardProxyServer` (Basic proxy auth) →
  same authed origin (407 challenge / proxy-passed origin 401 / full
  chain 200 with both credentials). All 7 scenarios asserted by
  `AuthenticatedClientServerDemoTest`; demos module 784/784.
- **Dependency mirror**: `lego-flow-http-auth-core` +
  `lego-flow-http-auth-basic-digest` added to `interop-tests/pom.xml`
  and the root `build.gradle.kts` interop list (same modules, same
  external references).
- **Pre-existing demo defect found and fixed**: `DemoRtpAll`'s
  collision-resolution assertion (`newSsrc != session.localSsrc()`)
  could never hold after the RtpSession contract change (resolveCollision
  adopts the new SSRC immediately) — verified pre-existing on pristine
  HEAD in a throwaway worktree; the demo now asserts the real contract
  (candidate differs from the old local SSRC AND is adopted).
- Docs: README (badge 606→627, socket quick-starts, demo table),
  AGENTS.md (socket-wiring invariants), ARCHITECTURE.md (Socket Wiring
  section), COMPLIANCE.md (verification-level legend; live evidence on
  §2.1, §3.3.2, §6.5, RFC 7235 §2.1), USAGE.md (entry points +
  socket-exchange scenario).

## 2026-12-24: rule audit of the #28 socket tests (CI 139166789010 follow-up) — positive-path budgets raised to the D-38/D-39 scale

- **Why** — the user directive after CI 139166789010: check whether the new tests AGAIN violated the documented test discipline. The #28 socket tests passed locally (a load-free regime), but their positive-path budgets were sized for the load-free micro-suite shape the D-38/SPSC history forbids: these suites run in a CI part worker under the documented 5–15 s dispatch regime (a 3-min whole-machine stall has been observed), and a budget shorter than the regime fails under load INSTEAD OF detecting a hang.
- **Findings** — `HttpClientSocketTest`: positive exchanges on a 5 s client read budget; the sendAsync latch `get(5 s)`. `HttpServerHostTest`: the raw-socket `exchange` helper was a 5 s one-shot `SO_TIMEOUT` — a quiet timeout THROWS `SocketTimeoutException` (the SPSC lost-wake signature: a starved peer reads as a failed exchange); the concurrent-requests test had an UNBOUNDED `future.get()` (a hang detector with no bound — only the CI watchdog would catch it); the custom-read-timeout test set the SERVER's read bound to 2 s, making the positive exchange depend on a sub-regime budget. `SocketHttpTransportTest`: the round-trip collect loop was unbounded; positive reads were 3 s/2 s one-shots. `HttpInteropTest` (interop): the sendAsync latch was 10 s — SHORTER than the client's own 30 s budget (the latch would mask a legitimate client-side timeout as a test timeout — the D-39 latch-outlasts-peer-budget rule).
- **Fixes** — positive paths now ride the scale: client read budget 30 s (D-38) in `HttpClientSocketTest`; `HttpServerHostTest.exchange` is a quiet-timeout-tolerant loop (30 s per-read kernel-timer quantum, 90 s overall deadline — the D-39 latch shape); `future.get(90 s)`; the custom-timeout fixture rides 30 s (any value proves the constructor parameter reaches the sockets). `SocketHttpTransportTest`'s positive collects are bounded loops (30 s deadline, 1 s quantum, quiet reads retry, EOF terminates). The 90 s sendAsync latches outlast the 30 s client budget in `HttpClientSocketTest` and `HttpInteropTest`. Negative pins keep their FAST values (timeout-branch pins: the 2 s client budget in `testStalledServerFailsWithTimeout`, the 300 ms / 100 ms slices — kernel-timer-bounded, asserting return values, never elapsed time).
- **Verification** — `:lego-flow-http:test` 627/627 green (fresh per-class XML; no test-count change — budgets and loop bounds only).

## 2026-12-24: services-branch HTTP — `HttpServerService` + `HttpClientService` (user directive)

- **Why** — user directive: "you mentioned direct sockets, but not services version of http — that is MUST to test also (both unit/integration and interop), so include services-based http server and http client into interops/demos". Investigation found the 4th instance of the "assumed, not verified" defect shape: `PipelineHttpTransport` (18 lines) was a placeholder adapter with ZERO usages — the service-branch HTTP client/server did not exist, while the socket branch (from the #28 effort) was fully wired and interop-verified.
- **Design** — the D-14 "both branches, one core" decision (the DNS module's precedent): the branch-neutral exchange logic was extracted into `core/HttpExchangeCore` (`prepareRequest`, `readRequest`, `writeResponse`, `readResponse` — retyped on the service module's `ByteTransport` SPI — and `serveExchange`, the per-connection read → parse → dispatch → write loop). The socket branch's `HttpServerHost`/`HttpClient` now DELEGATE to it (behavior preserved — 627/627 green before the service classes existed). Only the byte source/sink differs per branch; the protocol logic is never forked.
- **`HttpServerService`** (`server/`, + `HttpServerChannelHandler`) — the service-bound server: a non-blocking `ServerSocketChannel` on the channel manager's selector; per-connection `PipelineHttpTransport` created idempotently from BOTH `onConnect` and the first `onRead` (D-16 — the accept path is not ordered with the first read); the exchange runs on a virtual thread per connection (sync-primary: the blocking stream reads park in the ring while the selector feeds it); teardown is the D-12 flush-before-close order (drain → remove → close → close the accepted socket deterministically). Per-connection read/flush budget defaults to 90 s (D-38/D-39 — it must outlast the client's legitimate write-delivery worst case). A connect without a channel manager fails fast BEFORE the socket opens (no socket leak, clear error). `liveConnections()` is the observable a rig waits on before driving a deterministic teardown (a disconnect that lands before the accept closes the listener with the connection in the backlog — the client sees a RST, not the clean FIN the teardown test pins).
- **`HttpClientService`** (`client/`) — the service client: each `send` is a per-exchange connection (the DNS one-shot TCP fallback shape — a fresh non-blocking channel + `PipelineHttpTransport` registered under its own unique service name, the manager keys channels by name) driving the SAME `HttpExchangeCore.prepareRequest`/`readResponse`. One request per connection mirrors the socket branch's per-`send` fresh socket. Not retryable (a POST may have been delivered). Connect budget 30 s (D-38 — the async connect's dispatch rides the selector loop; a refused port fails fast through the manager's EOF path with the cause); read budget 30 s default (socket-branch parity — the whole-response-read deadline). `PipelineHttpTransport` gained the protocol-sized initial-ring constructor (the placeholder is now the production service-branch transport; 8 KB start for the short-lived exchanges — the DNS one-shot OOM shape, run 136373492986).
- **Tests** — `HttpServiceBranchE2ETest` (service client ↔ service server on the manager rig: GET round trip, POST body, 404 routing, 400 malformed request, 500 handler failure, the length-less response EOF branch over a raw length-less server, 10 concurrent exchanges, bounded connect failure on a closed port, the idle-exchange teardown — the server disconnect unblocks a parked exchange with a clean FIN; the client rides the 90 s D-39 scale — it must outlast the server's 90 s per-exchange worst case; class backstop 180 s; the 500 ms negative budget stays fast). `HttpServerServiceTest` / `HttpClientServiceTest` (builder wiring, descriptor fields, bounded-failure contracts). Module suite 644/644 (627 + 17).
- **Interop** — `HttpServiceBranchInteropTest` in the `interop-web` group (both roles against reference stacks): the service client → nginx (origin-form /echo, the exact JSON + Content-Type pass-through, 404, the RFC 7617 Basic-auth round trip against nginx `auth_basic`); the service server ← curl (200 round trip, the POST body round trip — curl's Content-Length body must arrive complete and be echoed exactly, 404). Full group 33/33 in a genuine `--rerun-tasks` run with nginx healthy (5 classes).
- **Demo** — `demos` `ssg.legoflow.http.demo.ServiceBranchServerClientDemo` (+ test): the manager rig + service server + service client end to end (GET, POST body echo, 404), torn down clients-before-server-manager-last.
- **Docs** — README (badge 627→644), AGENTS.md (service-branch interfaces + the exchange invariants, now branch-neutral), ARCHITECTURE.md (the Transport Wiring section, both branches + invariants), USAGE.md (both-branches status, the service entry points + scenario), the top `doc/REQUIREMENTS.md`, `interop-tests/doc/ci-groups.md` (interop-web line), `interop-tests/doc/REQUIREMENTS.md`, `interop-tests/doc/plans/WIP.md` (ledger), `demos/README.md` (badge 784→787 + composition row).

## 2026-12-24: http ↔ http-proxy coupling — the shared core's third driver + the compliance proxy rows

- **Why** — user directive: "http compliance refers to proxy as unimplemented while there's http-proxy module to fill the gap. ensure proxy functionality on base http is provided with http-proxy add-on and vice versa — http-proxy uses http when needed. extend tests (unit, integration, interop) and demos for combined http/http-proxy." Plus the strict stub rule (the 5th "assumed, not verified" finding of the effort — see web/http-proxy doc/REQUIREMENTS.md): prototype/stub code must be EXPLICITLY marked, never treated as READY/IMPLEMENTED; tests must not pin a stub's output as real behavior.
- **Core extension** — `HttpExchangeCore` gained `parseRequestOrBadRequest` (read → parse → 400-write in one step, the seam a host that must special-case a request before dispatching needs). `ForwardProxyServer` (http-proxy) deleted its forked read/parse/write helpers and now drives the SAME `readRequest` → `parseRequestOrBadRequest` → `writeResponse` steps the socket and service hosts run — the D-14 "both branches, one core" invariant extended to the proxy edge (branch forks remain forbidden).
- **Coupling, both directions** — http-proxy USES http: the lego `HttpClient` is now the forward upstream leg AND the reverse backend leg (the whole client → proxy → origin chain runs on lego components); `ProxyHandler` is the base-http slot for the add-on (any `HttpServerHost`/router runs a proxy). http "uses" http-proxy via the COMPLIANCE matrix: RFC 7230 §5.7 (message forwarding) and RFC 7235 §4.4 (Proxy-Authenticate/407) are NO LONGER "Not Implemented" — they are provided by the http-proxy add-on, with live references (interop-web `HttpProxyInteropTest` + `HttpProxyCombinedInteropTest`, chain integration tests).
- **Docs** — doc/COMPLIANCE.md (§5.7 + §4.4 rows → provided by the add-on with live refs; Known Limitations re-scoped to the add-on's explicit STUBs and the plain-HTTP upstream edge; test count 606 → 644), README/AGENTS/ARCHITECTURE (the exchange-core drivers list), the root AGENTS.md (new "Stub & Prototype Discipline" section — the rule codified), the top doc/REQUIREMENTS.md.
- **Verification** — `:lego-flow-http:test` 644/644 (fresh per-class XML); `:lego-flow-http-proxy:test` 256/256 (the add-on's own suite — see its REQUIREMENTS entry); interop-web 42/42 across 6 classes (new `HttpProxyCombinedInteropTest` 9/9 — lego client → lego proxy → nginx, both proxy roles), nginx verified healthy before the run, `--rerun-tasks` genuine rerun, per-class XML reconciled (WIP §8.23).

## 2026-12-30: Documentation audit (task #27, S2) — dropped the drifted Table of Contents from doc/REQUIREMENTS.md

The TOC blocks had drifted from the actual heading order (the root README's
carried the same defect and was fixed in the same arc); append-only history
and all commit entries are unchanged. S2 also removed the stale
`Total Tests` header lines from the same files' headers (the count lives in
the module README's Tests badge — the Documentation Scoping rule).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the http README's demo table names now link each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 9110 (semantics) + RFC 9112 (framing) + RFC 6455 (WebSocket) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
