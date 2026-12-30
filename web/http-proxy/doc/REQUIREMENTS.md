# HTTP Proxy Module -- Requirements

## Initial Implementation

### Original Request
> Create a new `http-proxy` module implementing HTTP proxy functionality -- both forward proxy and reverse proxy. This should be pluggable into the existing HTTP server/client infrastructure.

### Reformulated Requirements

1. **Forward Proxy**: Handle CONNECT method for HTTPS tunneling, plain HTTP request forwarding with URI rewriting, configurable access control, connection pooling, Via and X-Forwarded-For headers
2. **Reverse Proxy**: Path-based routing to backends, load balancing (round-robin, least-connections), health checking, header rewriting, path prefix stripping, WebSocket proxy support, streaming body forwarding
3. **Caching Proxy**: Honor Cache-Control/Expires/ETag/Last-Modified, pluggable cache storage, cache invalidation on PUT/POST/DELETE, conditional request forwarding
4. **Authentication**: Proxy-Authorization/Proxy-Authenticate per RFC 7235 section 4.3-4.4, HTTP Basic authentication
5. **Integration**: HttpRequestHandler integration for HttpRouter, ProxyFilter for request/response modification, ProxyErrorHandler for 502/504/503
6. **Testing**: 150+ tests covering all components

### Final Design Decisions

- Forward proxy and reverse proxy are separate classes (`ForwardProxy`, `ReverseProxy`) with distinct configurations
- `ProxyHandler` bridges to `HttpRequestHandler` for integration with `HttpRouter`
- Load balancing is strategy-based via `LoadBalancer` interface
- Caching wraps `ReverseProxy` as a decorator (`CachingProxy`)
- Cache storage is pluggable via `ProxyCacheStore` interface with `InMemoryProxyCacheStore` default
- Access control for forward proxy is pluggable via `ProxyAccessControl` interface
- Virtual threads used for CONNECT tunnel relay
- `ProxyHeaders` utility class for standard proxy header manipulation

### Implementation Details

#### Files Created
- **Common**: ProxyHandler, ProxyHeaders, ProxyFilter, ProxyErrorHandler
- **Forward**: ForwardProxy, ForwardProxyConfig, ProxyAccessControl, HostBasedAccessControl, ConnectTunnel
- **Reverse**: ReverseProxy, ReverseProxyConfig, BackendServer, LoadBalancer, RoundRobinBalancer, LeastConnectionsBalancer, HealthChecker, ProxyRoute
- **Cache**: CachingProxy, ProxyCacheConfig, ProxyCacheStore, InMemoryProxyCacheStore
- **Auth**: ProxyAuthenticator, BasicProxyAuth, ProxyAuthHandler
- **Demos**: SimpleForwardProxyDemo, ReverseProxyDemo, CachingProxyDemo, LoadBalancedProxyDemo

### Test Coverage

- 251 tests passing across 17 test classes
- Forward proxy: 15 tests (plain HTTP, CONNECT, Via, XFF, access control, auth, filters)
- CONNECT tunnel: 9 tests (creation, bidirectional relay, counters, close)
- Access control: 14 tests (allow/deny lists, case insensitivity, empty lists)
- Reverse proxy: 15 tests (routing, path stripping, host rewriting, WebSocket, filters)
- Load balancer: 13 tests (round-robin, weighted, least-connections, unhealthy)
- Health checker: 12 tests (add/remove, healthy/unhealthy, start/stop, exceptions)
- Proxy route: 18 tests (matching, rewriting, factories, strip prefix)
- Backend server: 14 tests (creation, health, connections, equality)
- Caching proxy: 15 tests (hits/misses, invalidation, conditional, no-cache, no-store)
- Cache store: 20 tests (LRU eviction, size limits, hit ratio, expiry)
- Auth: 13 + 10 tests (Basic auth, challenge, handler)
- Headers: 14 tests (XFF, Via, proto, host, real-ip)
- Filters: 10 tests (identity, chaining, ordering)
- Error handler: 12 tests (502/504/503, exception mapping)
- Proxy handler: 8 tests (forward/reverse integration)
- Demo tests: 10 + 10 + 9 + 10 tests

---

## Commit: `pending` - HTTP Forward Proxy Real Forwarding + DemoHttpProxyAll (2026-07-07)

### Original Request
> Implement HTTP Forward Proxy real forwarding using java.net.http.HttpClient instead of returning 502. Create DemoHttpProxyAll comprehensive demo covering all proxy module features. Add DemoHttpProxyAllTest.

### Reformulated Requirements

1. **ForwardProxy real forwarding**: Replace the 502-returning `simulateUpstreamRequest()` default with a real `java.net.http.HttpClient` implementation that opens connections to upstream servers, forwards requests, and maps responses back
2. **Error handling**: `ConnectException` produces 502, `HttpTimeoutException`/`SocketTimeoutException` produces 504, `IOException` produces 502, `InterruptedException` produces 502
3. **Hop-by-hop header filtering**: Strip restricted and hop-by-hop headers when forwarding to/from upstream
4. **DemoHttpProxyAll**: Comprehensive demo class with `Results` record and `runAll()` method covering 7 feature areas
5. **DemoHttpProxyAllTest**: Test class verifying all 7 feature areas pass
6. **Backward compatibility**: All existing tests (which override `simulateUpstreamRequest()`) must continue to pass

### Final Design Decisions

- Real forwarding uses `java.net.http.HttpClient` (JDK built-in, no external dependencies)
- `simulateUpstreamRequest()` remains `protected` and overridable for testing
- Hop-by-hop headers managed via `RESTRICTED_HEADERS` and `RESPONSE_HOP_BY_HOP` constant sets
- `HttpClient` instances are created per request with `try-with-resources` for clean lifecycle
- Follow redirects disabled (`Redirect.NEVER`) since the proxy should not follow redirects on behalf of the client
- DemoHttpProxyAll covers: forward proxy, reverse proxy, filters, caching, CONNECT tunnel, proxy headers, error handling

### Implementation Details

#### Files Modified
- `web/http-proxy/src/main/java/ssg/legoflow/http/proxy/forward/ForwardProxy.java` -- replaced stub `simulateUpstreamRequest()` with real `java.net.http.HttpClient` forwarding, added `mapUpstreamResponse()`, `RESTRICTED_HEADERS`, `RESPONSE_HOP_BY_HOP`

#### Files Created
- `web/http-proxy/src/main/java/ssg/legoflow/http/proxy/demo/DemoHttpProxyAll.java` -- comprehensive demo with 7 feature sections
- `web/http-proxy/src/test/java/ssg/legoflow/http/proxy/demo/DemoHttpProxyAllTest.java` -- functional test

### Test Coverage

- 1 new test class: DemoHttpProxyAllTest (1 test verifying 7 feature areas)
- Total tests: 252 passing across 18 test classes

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~50000 |
| Agent tool calls | ~30 |
| Agent wall time | ~15 min |
| Files created/modified | 3 |
| Lines added/removed | +400 / -5 |
| Tests added | 1 (total: 252) |

---

## Commit: (planned) — Proxy Cluster Health Monitor (Phase 7)

### Original Request
> "investigate cluster-related protocols and choose most popular for each cluster functionality. Cover generic networking as well as HTTP-related activities (supporting web servers cluster). Create plan with reasonable split into phases."

### Reformulated Requirements
1. Define `ClusterHealthMonitor` — monitors health of backend servers in a proxy cluster
2. Define `ProxyClusterConfig` — configuration for cluster-aware proxy backend groups
3. Health monitor must detect unhealthy backends and trigger removal from pool
4. Support configurable health check thresholds (unhealthy, recovery)
5. Emit `HealthEvent` on state transitions for external listeners
6. Backend recovery must be detected and server re-included

### Final Design Decisions
- **Package:** `ssg.legoflow.http.proxy.cluster` (extension to existing http-proxy module)
- **Dependencies:** `network/cluster/core` for `ClusterNode`
- **Health check:** configurable thresholds for unhealthy detection and recovery
- **Event-driven:** health events published to listener callback
- **Reuses `BackendServer` model** from http-proxy for backend representation

### Implementation Details
- `ClusterHealthMonitor.java` — tracks backend health, emits events on transitions
- `ProxyClusterConfig.java` — backend group, thresholds, scheduling config

### Test Coverage
| Test Class | Coverage |
|-----------|----------|
| `ClusterHealthMonitorTest` | Health transitions, thresholds, recovery, event emission |
| **Tests added**: 1 |

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~4000 |
| Agent tool calls | ~10 |
| Agent wall time | ~12 min |
| Files created/modified | 5 |
| Lines added/removed | +200 / -1 |
| Tests added | 1 |

---

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-24: interops-ext — the forward proxy got its missing server component (ForwardProxyServer) + live curl/nginx interop

### The defect (the "assumed, not verified" shape, task #27)
The forward proxy had NO socket-bound server component: every test drove the handler level, and the upstream seam `simulateUpstreamRequest()` was overridden with a MOCK in the unit tests — the real forward path (JDK `HttpClient` → socket → origin) was never exercised anywhere. The advertised "HTTPS tunneling via CONNECT with bidirectional byte relay" was wired nowhere: `ForwardProxy.handleConnect` returned a 200 with a comment ("in a real scenario, the socket I/O would be handled externally") and `ConnectTunnel` was an isolated class no production path constructed. The COMPLIANCE matrix claimed the four §4.3.6 rows "✅ Implemented | ConnectTunnelTest" — the relay's unit test does not prove a proxy handles CONNECT.

### Fix
- **`ForwardProxyServer`** (new, `forward` package) — the socket-bound host, the same proven shape as the UPnP device HTTP host: accept loop on virtual threads, requests parsed with the lego-flow `HttpProtocolCodec` (which preserves the absolute-form request target verbatim — verified: `GET http://host:port/path` reaches `ForwardProxy.parseTarget` intact), plain requests dispatched to `ForwardProxy.handleRequest`, responses serialized with normalized `Content-Length` + `Connection: close` (one request per connection). CONNECT is served by the SERVER (the handler path returns a response object and cannot relay): guard checks in the `handleRequest` order (method, auth, target, access control), upstream `Socket` (config connection timeout), raw `200 Connection Established`, then the `ConnectTunnel` relay. The config read timeout is applied to the client AND upstream sockets and doubles as the tunnel idle bound (a blocked relay read outlasting it raises `SocketTimeoutException` and tears the tunnel down). `ForwardProxy` gained a `getAuthenticator()` accessor.
- **`ConnectTunnel` EOF propagation** (caught live by the interop's first run): the relay stopped on one direction's EOF without tearing down the other — after nginx closed (`Connection: close`), the client-side read PARKED for the full 30 s socket timeout instead of ending the tunnel. Now the finishing relay closes the peer relay's input (waking its blocked read) and output (delivering FIN), so an EOF in either direction ends the tunnel in both.
- **`ForwardProxyServerTest`** (new, 10 loopback E2E tests, self-hosted origin) — the real upstream path for the first time: absolute-form rewrite to origin form (the origin records the request line it saw), body/header pass-through, 502 on refused upstream, 403 deny (origin never reached), 407 challenge / authenticated pass / wrong-password 407, CONNECT relay in BOTH directions, CONNECT deny (403) and CONNECT refused (502). Wire finding pinned in the tests: lego serializes header names lowercase (RFC 7230 §3.2 — case-insensitive; assertions are case-insensitive).
- **`HttpProxyInteropTest`** (new, `interop-web`, 9 tests, reference client curl + nginx 1.27 origin): live forwarding (body + Via + origin-form rewrite via the nginx `/echo` endpoint), JSON pass-through, 407/Proxy-Authenticate challenge, `--proxy-user` authenticated pass, wrong-password 407, allow-list 403, unreachable upstream 502, and the CONNECT tunnel driven with a raw socket through a real HTTP exchange to the live nginx origin (tunnel count asserted).

### Verification (protocol: compose up + healthy → run exactly the group → reconcile per-class XML → WIP §8.19)
- `:lego-flow-http-proxy:test` 247/247 (was 237; +10 `ForwardProxyServerTest`) — the pre-existing `ConnectTunnelTest` still green after the EOF-propagation change.
- `interop-web` 14/14 in TWO genuine runs (the second `--rerun-tasks`): HttpProxyInteropTest 9/9, HttpNginxInteropTest 4/4, HttpInteropTest 1/1 — per-class result XML reconciled, fresh timestamps.
- Dependency mirror updated per the rule: `lego-flow-http-proxy` added to `interop-tests/pom.xml` AND the root `build.gradle.kts` interop list.

### Docs
README badge 237 → 247 + ForwardProxyServer feature line; ARCHITECTURE.md (server-path diagram, relay + idle-bound invariants); COMPLIANCE.md (the §4.3.6 rows now cite the server path, the loopback E2E and the LIVE interop — the lone "ConnectTunnelTest" verification removed); AGENTS.md (transport-agnostic vs socket-bound split, forward-proxy invariants, the real-forward-path testing rule).

## 2026-12-24: the hidden fakes came out — real lego-client legs, real probes, explicit STUB marks + the strict rule

### The defect (the "assumed, not verified" shape, tasks #45-47)
The user's quality directive after the SNMP stub discovery ("an implementation must be complete and verified against specifications") was proven again in THIS module: it was declared "implemented" with hidden fakes where real behavior was required —
- `ForwardProxy`'s upstream leg was a CANNED response (`simulateUpstreamRequest` returning fabricated bodies); the README/AGENTS claim of "real TCP connections via `java.net.http.HttpClient`" described a leg that was never the default path.
- `ReverseProxy`'s backend leg was the same canned shape (`simulateBackendResponse`); unit tests asserted the canned bodies (`"backend:8080"`) as if they were behavior.
- `HealthChecker`'s DEFAULT probe was `_ -> true` — an unresolvable `"b1":8080` "verified" as healthy, and a test (`testDefaultHealthCheckAlwaysHealthy`) PINNED that fake.
- `ClusterHealthMonitor`'s probe was a FLAG ECHO — the caller's own state answered its own check (circular: always consistent, never true).
- TLS was GUESSED from port 443; the docs said nothing about the fact that the forward path has no TLS upstream at all.

### Fix (the strict rule applied)
- **Real legs** — `ForwardProxy.performUpstreamRequest` (renamed from `simulateUpstreamRequest`) and `ReverseProxy.performBackendRequest` are now the lego-flow `HttpClient` (socket branch, one request per connection): the proxy is a lego client to the origin/backend, the whole chain runs on the same exchange core. Error mapping: read deadline → 504, refusal/other I/O → 502 (`ProxyErrorHandler`).
- **Real probes** — `HealthChecker`'s default is a real HTTP GET to the backend's root over the lego client (healthy = status < 400); `probeBackend` is package-visible so tests pin the REAL probe (live lego responder → healthy, dead port → unhealthy). `ClusterHealthMonitor.checkBackend` is a real HTTP GET to `healthCheckPath` bounded by the new `ProxyClusterConfig.probeTimeout` (5 s default; builder-only — the record's canonical constructor had no callers).
- **Explicit edges, no guesses** — an `https://` absolute-form target answers 502 "TLS upstream not supported by this proxy — use CONNECT for \<host\>"; TLS rides the CONNECT tunnel.
- **Explicit STUB marks** — `ForwardProxy.handleConnect` (handler path: decision answer only; the real relay is `ForwardProxyServer.handleConnect`) and `ReverseProxy.handleWebSocketUpgrade` (101 without relaying) carry STUB javadoc; the pin test was renamed `testWebSocketUpgradeStubAnswers101`.
- **Shared core** — `ForwardProxyServer` deleted its forked read/parse/write helpers (~5 methods) and drives the base http module's `HttpExchangeCore` (`readRequest` / `parseRequestOrBadRequest` / `writeResponse`) — the same D-14 core the base hosts run.
- **Tests** — the five canned-body pins (`ReverseProxyTest` basic routing / Via / filter / longest-prefix, `ProxyHandlerTest.testReverseProxyHandler`) and the fake-default pin (`HealthCheckerTest`) converted to real-path tests against live lego `HttpServerHost` backends. New chain integration classes (the combined http ↔ http-proxy wiring, no seam overrides): `ForwardProxyChainIntegrationTest` (lego client → ForwardProxyServer → live origin: absolute-form GET/POST, 502 on a genuine refusal through the REAL leg, the 407 → `Proxy-Authorization` → 200 exchange) and `ReverseProxyChainIntegrationTest` (lego client → `HttpServerHost(ProxyHandler)` → 2 live backends: 200 + stripped path, round-robin both-served, POST body, 404 no-route, 503 all-unhealthy).
- **Demos** (the `demos` module) — `SimpleForwardProxyDemo` / `ReverseProxyDemo` / `LoadBalancedProxyDemo` rewritten as real loopback lego chains (no canned responses, no seam overrides); `DemoHttpProxyAll`'s reverse section runs live backends and its 502 section hits a genuine connection refusal; the class javadoc states which sections are real legs vs explicit decision-logic pins.
- **Interop** — new `HttpProxyCombinedInteropTest` in `interop-web` (9 tests): the lego client → lego proxy → nginx direction the sibling curl-driven class cannot reach — absolute-form GET with `Via`, origin-form rewrite, exact `/api/data` JSON bytes, POST, the 407/`Proxy-Authenticate`/`Proxy-Authorization` round trip, 502 dead upstream, 403 allow-list, and the reverse edge (lego client → `ProxyHandler` host → nginx backend, 503 all-unhealthy).
- **Docs** — README (badge 247 → 256; the JDK-HttpClient and "WebSocket upgrade forwarding" claims corrected; the STUB marks), AGENTS.md (lego-client legs, seam contract, chain-integration classes, the rule), ARCHITECTURE.md (the real legs, the explicit STUBs, the shared core, the probe design), COMPLIANCE.md (the CONNECT stub wording, the live 407 refs, 256), the root AGENTS.md (the new "Stub & Prototype Discipline" section), web/http doc/COMPLIANCE.md (the §5.7 / §4.4 rows now point at this add-on with live refs).

### Verification (protocol: compose up + healthy → run the group → reconcile per-class XML → WIP §8.23)
- `:lego-flow-http-proxy:test` 256/256 (18 → 20 classes; +9 chain integration; the converted pins all ride the real leg).
- `:lego-flow-http:test` 644/644 (fresh per-class XML — the core change is driver-neutral).
- interop-web 42/42 across 6 classes in a genuine `--rerun-tasks` run, nginx verified healthy BEFORE the run, per-class XML reconciled, nginx stopped after.
- Dependency mirror: UNCHANGED (`lego-flow-http` + `lego-flow-http-proxy` already in both mirror files).

## 2026-12-30: doc/specs pin — reference spec pinned locally (task #48)

doc/specs: RFC 9110 (the HTTP messages the proxy forwards) local copy. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
