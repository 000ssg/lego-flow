# HTTP Proxy Module -- Architecture

## Module Purpose

Provides pluggable HTTP forward and reverse proxy functionality that integrates with the existing `http` module's server/client infrastructure.

## Key Abstractions

### Forward Proxy Layer
- `ForwardProxy` is the TRANSPORT-AGNOSTIC request handler: it receives client requests, parses target from URI or Host header, applies access control, adds proxy headers, and forwards to upstream using the lego-flow `HttpClient` (socket branch — a real TCP exchange, one request per connection). The whole client → proxy → origin chain therefore runs on lego components
- `performUpstreamRequest()` opens the real exchange via the lego client and maps failures (502 for connection failure, 504 for the read deadline); it is the documented seam — overriding it is decision-logic-only, never the real path
- Hop-by-hop headers (`connection`, `transfer-encoding`, `proxy-authorization`, `upgrade`, …) are stripped before the upstream leg (`removeHopByHopHeaders`)
- `https://` absolute-form targets are NOT forwarded as plain requests — they answer 502 "TLS upstream not supported — use CONNECT"; TLS rides the CONNECT tunnel. The old port-443 TLS guess is gone
- The handler-path CONNECT is an explicit STUB (a decision answer — a handler cannot relay bytes); the real bidirectional relay is the server path below
- `ForwardProxyServer` is the SOCKET-BOUND host: an accept loop on virtual threads driving the shared `HttpExchangeCore` exchange steps (read → `parseRequestOrBadRequest` → `writeResponse` — the same core the base http hosts run, D-14 "both branches, one core"; the forked read/parse/write helpers were deleted), dispatches plain requests to the proxy, and serves CONNECT — upstream `Socket` + `ConnectTunnel` between the client and upstream streams. One request per connection, `Connection: close`; the config's read timeout is applied to both the client and upstream sockets and doubles as the tunnel idle bound
- `ConnectTunnel` handles HTTPS tunneling: two virtual threads relay bytes bidirectionally between client and upstream server; when either direction hits EOF or an error it tears the tunnel down in BOTH directions (closes the peer relay's streams — without that, an upstream close parks the client-side read for the full socket timeout)
- `ProxyAccessControl` interface allows pluggable host-based allow/deny rules

### Reverse Proxy Layer
- `ReverseProxy` matches incoming paths to `ProxyRoute` definitions (longest-prefix-first), selects a `BackendServer` via `LoadBalancer`, rewrites headers, and forwards to the backend over the lego-flow `HttpClient` (the real backend leg; `performBackendRequest()` is the documented seam). The WebSocket upgrade answer is an explicit STUB (101 without relaying — a real WebSocket proxy needs a server-path tunnel)
- `LoadBalancer` interface with `RoundRobinBalancer` (weighted) and `LeastConnectionsBalancer` implementations
- `HealthChecker` runs periodic checks against backends using a `ScheduledExecutorService`; the DEFAULT probe is a real HTTP GET to the backend's root over the lego client (healthy = status < 400). It is inert until the caller starts it — the handler owns no lifecycle
- `ClusterHealthMonitor` runs the cluster-level probes: a real HTTP GET to `healthCheckPath` bounded by `probeTimeout`, feeding the flapping thresholds (consecutive failures → UNHEALTHY, consecutive successes → RECOVERED)

### Caching Layer
- `CachingProxy` wraps `ReverseProxy` as a decorator, intercepting cacheable GET/HEAD requests
- `ProxyCacheStore` interface with `InMemoryProxyCacheStore` (LRU, read-write locked) implementation
- Respects Cache-Control, ETag, Last-Modified; invalidates on POST/PUT/DELETE

### Integration Layer
- `ProxyHandler` implements `HttpRequestHandler` for use with `HttpRouter`
- `ProxyFilter` interface for request/response modification in the proxy pipeline
- `ProxyHeaders` utility for standard proxy header manipulation (XFF, Via, X-Real-IP)
- `ProxyErrorHandler` produces 502/504/503 responses

### Cluster Layer
- `ClusterHealthMonitor` runs periodic backend health checks on a daemon scheduler and emits `HealthEvent`s (UNHEALTHY, RECOVERED, ADDED, REMOVED) to a listener
- `ProxyClusterConfig` carries the monitored backends and check interval

## Design Patterns

| Pattern | Usage |
|---------|-------|
| Strategy | `LoadBalancer` for backend selection, `ProxyAccessControl` for access rules |
| Decorator | `CachingProxy` wraps `ReverseProxy` |
| Observer | `HealthChecker` monitors `BackendServer` health |
| Chain of Responsibility | `ProxyFilter` chain for request/response modification |
| Adapter | `ProxyHandler` adapts proxy to `HttpRequestHandler` |

## Data Flow

### Forward Proxy
```mermaid
graph TD
    S["ForwardProxyServer<br/>(accept loop, virtual threads)"] --> P["Parse with HttpProtocolCodec"]
    P --> G{"CONNECT?"}
    G -->|Yes| C1["Guard checks<br/>(auth, target, access control)"]
    C1 --> C2["Connect upstream socket"]
    C2 --> C3["200 Connection Established"]
    C3 --> C4["ConnectTunnel<br/>(bidirectional relay)"]
    G -->|No| B["ForwardProxy.handleRequest()"]
    B --> CH["Check method allowed"]
    CH --> D["Authenticate (if required)"]
    D --> E["Parse target from URI"]
    E --> F["Check access control"]
    F --> I["Add proxy headers"]
    I --> J["Apply filters"]
    J --> K["Forward to upstream via lego HttpClient"]
    K --> L["Apply response filters"]
    L --> M["Serialize response (Connection: close)"]
```

### Reverse Proxy
```mermaid
graph TD
    A["Client Request"] --> B["ReverseProxy.handleRequest()"]
    B --> C["Match route (longest prefix first)"]
    C --> D["Select backend (LoadBalancer)"]
    D --> E["Rewrite path (strip prefix if configured)"]
    E --> F["Rewrite headers (Host, X-Forwarded-*)"]
    F --> G["Apply request filters"]
    G --> H["Forward to backend"]
    H --> I["Apply response filters"]
    I --> J["Return"]
```

### Caching Proxy
```mermaid
graph TD
    A["Client Request"] --> B["CachingProxy.handleRequest()"]
    B --> C{"POST/PUT/DELETE?"}
    C -->|Yes| D["Invalidate cache"] --> E["Forward"]
    C -->|No| F{"Cache hit?"}
    F -->|Yes| G["Serve from cache"]
    F -->|No| H{"Conditional (ETag/Last-Modified)?"}
    H -->|Match| I["304 Not Modified"]
    H -->|No match| J["Forward to upstream"]
    J --> K["Cache response"]
    K --> L["Return"]
```

## Thread Safety

- `BackendServer` uses `AtomicBoolean`, `AtomicInteger`, `AtomicLong` for thread-safe counters
- `InMemoryProxyCacheStore` uses `ReentrantReadWriteLock` for concurrent access
- `HealthChecker` uses `ScheduledExecutorService` with daemon threads
- `ConnectTunnel` uses virtual threads for relay, `AtomicBoolean` for active state
- Route and filter lists use `CopyOnWriteArrayList`

## Extension Points

- `LoadBalancer` -- custom load balancing strategies
- `ProxyCacheStore` -- custom cache storage (Redis, disk, etc.)
- `ProxyAccessControl` -- custom access control rules
- `ProxyFilter` -- request/response modification
- `ProxyAuthenticator` -- custom authentication schemes
- `ForwardProxy.performUpstreamRequest()` -- seam for custom upstream communication (default is the real lego `HttpClient` leg; overriding = decision-logic-only)
- `ReverseProxy.performBackendRequest()` / `setRequestForwarder()` -- seam for custom backend communication (same contract)
- `HealthChecker.setHealthCheckFunction()` -- custom probe (default is a real HTTP GET over the lego client)

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../../../doc/ARCHITECTURE.md) | [Root README](../../../README.md)
