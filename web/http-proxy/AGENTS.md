# web / http-proxy — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **http-proxy** module provides HTTP forward and reverse proxy functionality, pluggable into the existing HTTP server/client infrastructure. It supports HTTPS tunneling (CONNECT method), load balancing, health checking, caching, authentication, and request/response filtering.

## Key Interfaces

### Forward Proxy
- **ForwardProxy** -- TRANSPORT-AGNOSTIC request handler: parses the target, applies access control/auth, adds proxy headers, and forwards plain HTTP via `java.net.http.HttpClient` with real TCP connections and proper error handling (502/504). `simulateUpstreamRequest()` is the upstream seam (overridable) — tests that override it exercise the DECISION logic only, never the real forward path
- **ForwardProxyServer** -- the SOCKET-BOUND host (same shape as the UPnP device HTTP host): accept loop on virtual threads, `HttpProtocolCodec` parsing, plain requests dispatched to the proxy, CONNECT served by the server (upstream socket + `ConnectTunnel` relay). One request per connection, `Connection: close`; the config's read timeout is applied to the client AND upstream sockets and is the tunnel idle bound
- **ProxyAccessControl** -- interface for allow/deny rules
- **ConnectTunnel** -- bidirectional byte relay for HTTPS tunnels; an EOF/error in either direction tears the tunnel down in BOTH (closes the peer relay's streams — an upstream close must not park the client-side read for the socket timeout)
- **ForwardProxyConfig** -- allowed methods, timeouts, auth requirements

#### Forward-proxy invariants
- The CONNECT relay lives in the SERVER path, never the handler path — a handler returns a response object and cannot relay bytes. Keep the guard checks in `ForwardProxyServer.handleConnect` in the same order as `ForwardProxy.handleRequest` (method, auth, target, access control).
- Do not "simplify" `ConnectTunnel` back to a relay that stops on one direction's EOF without tearing down the other — the interop caught that shape live (client read parked for the full 30 s timeout after nginx closed).
- The real upstream path (JDK `HttpClient` inside `simulateUpstreamRequest`) is verified only by `ForwardProxyServerTest` (loopback) and the `interop-web` interop (curl + nginx) — new forwarding behavior needs a test on the real path, not a mock override.

### Reverse Proxy
- **ReverseProxy** -- path-based routing to backend servers
- **LoadBalancer** -- strategy interface (round-robin, least-connections)
- **HealthChecker** -- periodic backend health monitoring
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
- **ClusterHealthMonitor** -- periodic backend health checks emitting `HealthEvent`s to a listener (AutoCloseable)
- **ProxyClusterConfig** -- cluster configuration (backends, check interval) for the health monitor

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
- Test classes cover: forward proxy (real HttpClient forwarding), CONNECT tunnel, access control, reverse proxy, load balancers, health checker, routes, caching, cache store, auth, demos (including DemoHttpProxyAll), headers, filters, error handling
