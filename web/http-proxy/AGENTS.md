# web / http-proxy — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **http-proxy** module provides HTTP forward and reverse proxy functionality, pluggable into the existing HTTP server/client infrastructure. It supports HTTPS tunneling (CONNECT method), load balancing, health checking, caching, authentication, and request/response filtering.

**Coupling to the base http module (both directions):** the lego `HttpClient` (socket branch) IS the forward upstream leg AND the reverse backend leg — the whole client → proxy → origin chain runs on lego components over the shared `HttpExchangeCore`. Conversely, the base http hosts run this module's `ProxyHandler` edge (`ProxyHandler.forForwardProxy/forReverseProxy` on any `HttpServerHost`/router). The root AGENTS.md "Stub & Prototype Discipline" section applies with particular force here — this module's hidden-fake history (canned "forwarding", always-healthy probe) is the lesson record.

## Key Interfaces

### Forward Proxy
- **ForwardProxy** -- TRANSPORT-AGNOSTIC request handler: parses the target, applies access control/auth, adds proxy headers, and forwards plain HTTP via the lego-flow `HttpClient` (socket branch — a real TCP exchange, one request per connection) with error mapping (timeout → 504, refusal/other I/O → 502). `performUpstreamRequest()` is the upstream seam (overridable) — overriding it (in a test or demo) exercises the DECISION logic only, never the real forward path. The handler-path CONNECT is an explicit STUB (decision answer only). An `https://` absolute-form target gets an explicit 502 — TLS rides the CONNECT tunnel, it is never guessed
- **ForwardProxyServer** -- the SOCKET-BOUND host: accept loop on virtual threads driving the shared `HttpExchangeCore` exchange steps (read → `parseRequestOrBadRequest` → `writeResponse` — the same core the base http hosts run; the forked read/parse/write helpers were deleted), plain requests dispatched to the proxy, CONNECT served by the server (upstream socket + `ConnectTunnel` relay). One request per connection, `Connection: close`; the config's read timeout is applied to the client AND upstream sockets and is the tunnel idle bound
- **ProxyAccessControl** -- interface for allow/deny rules
- **ConnectTunnel** -- bidirectional byte relay for HTTPS tunnels; an EOF/error in either direction tears the tunnel down in BOTH (closes the peer relay's streams — an upstream close must not park the client-side read for the socket timeout)
- **ForwardProxyConfig** -- allowed methods, timeouts, auth requirements

#### Forward-proxy invariants
- The CONNECT relay lives in the SERVER path, never the handler path — a handler returns a response object and cannot relay bytes (the handler's `handleConnect` is marked STUB). Keep the guard checks in `ForwardProxyServer.handleConnect` in the same order as `ForwardProxy.handleRequest` (method, auth, target, access control).
- Do not "simplify" `ConnectTunnel` back to a relay that stops on one direction's EOF without tearing down the other — the interop caught that shape live (client read parked for the full 30 s timeout after nginx closed).
- The real upstream path (lego `HttpClient` inside `performUpstreamRequest`) is verified by `ForwardProxyServerTest` (loopback), `ForwardProxyChainIntegrationTest` (lego client → proxy server → live origin, incl. the 407 exchange), and the `interop-web` interop vs nginx (curl AND lego client roles — `HttpProxyInteropTest` + `HttpProxyCombinedInteropTest`) — new forwarding behavior needs a test on the real path, not a seam override.

### Reverse Proxy
- **ReverseProxy** -- path-based routing to backend servers; the backend leg is the lego-flow `HttpClient` (a real TCP exchange to each backend). `performBackendRequest()` is the seam (the `setRequestForwarder` slot too) — decision-logic-only when overridden. The WebSocket upgrade answer is an explicit STUB (101 without relaying)
- **LoadBalancer** -- strategy interface (round-robin, least-connections)
- **HealthChecker** -- periodic backend health monitoring; the DEFAULT probe is a real HTTP GET to the backend's root (healthy = status < 400) over the lego client, and it is INERT until the caller starts it — the handler owns no lifecycle. `probeBackend` is package-visible so tests pin the REAL probe (live responder → healthy, dead port → unhealthy), never a fake
- **ProxyRoute** -- route definition: path prefix to backends
- **BackendServer** -- backend definition with health/connection tracking

### Caching
- **CachingProxy** -- wraps ReverseProxy with HTTP caching
- **ProxyCacheStore** -- pluggable cache storage interface
- **InMemoryProxyCacheStore** -- LRU in-memory implementation

### Authentication
- **ProxyAuthenticator** -- interface for proxy auth (RFC 7235 section 4.3)
- **BasicProxyAuth** -- HTTP Basic proxy authentication
- **ProxyAuthHandler** -- 407 response handling

### Common
- **ProxyHandler** -- HttpRequestHandler integration for HttpRouter
- **ProxyHeaders** -- X-Forwarded-For/Proto/Host, Via, X-Real-IP utilities
- **ProxyFilter** -- request/response modification interface
- **ProxyErrorHandler** -- 502/504/503 error responses

### Cluster
- **ClusterHealthMonitor** -- periodic backend health checks (a real HTTP GET to `healthCheckPath`, bounded by `probeTimeout`) emitting `HealthEvent`s to a listener (AutoCloseable)
- **ProxyClusterConfig** -- cluster configuration (backends, health check path, check interval, probe timeout, flapping thresholds) for the health monitor

## Package Structure

```
ssg.legoflow.http.proxy/
  forward/       -- forward proxy, CONNECT tunnel, access control
  reverse/       -- reverse proxy, load balancers, health checker, routes
  cache/         -- caching proxy, cache store, in-memory LRU
  auth/          -- proxy authentication (Basic, handler)
  cluster/       -- ClusterHealthMonitor, ProxyClusterConfig
```

Demo applications (`DemoHttpProxyAll`, `SimpleForwardProxyDemo`, `ReverseProxyDemo`, `CachingProxyDemo`, `LoadBalancedProxyDemo`) live in the top-level `demos` module (`ssg.legoflow.http.proxy.demo`), not in this module.

## Dependencies

- **blocks** -- core DP/DF framework
- **service** -- service lifecycle
- **http** -- HTTP protocol, HttpRequestHandler, HttpRouter, HttpServer, HttpClient

## Testing

- **Framework**: JUnit 5 + AssertJ
- Test classes cover: forward proxy (the real lego `HttpClient` upstream leg), CONNECT tunnel, access control, reverse proxy, chain integration (the combined http ↔ http-proxy wiring: `ForwardProxyChainIntegrationTest`, `ReverseProxyChainIntegrationTest` — lego client → proxy server/edge → live lego backends, no seam overrides), load balancers, health checker (real-probe pins), routes, caching, cache store, auth, demos (including DemoHttpProxyAll), headers, filters, error handling
- Per the root Stub & Prototype Discipline: tests ride the real path (self-started hosts / loopback); a seam-override test is visible decision-logic pinning only, and a STUB's output is pinned in a test whose NAME says it is a stub
