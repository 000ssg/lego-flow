# HTTP Proxy Module -- Architecture

## Module Purpose

Provides pluggable HTTP forward and reverse proxy functionality that integrates with the existing `http` module's server/client infrastructure.

## Key Abstractions

### Forward Proxy Layer
- `ForwardProxy` is the TRANSPORT-AGNOSTIC request handler: it receives client requests, parses target from URI or Host header, applies access control, adds proxy headers, and forwards to upstream using `java.net.http.HttpClient`
- Default `simulateUpstreamRequest()` opens real TCP connections via JDK `HttpClient`, maps request/response headers, and handles errors (502 for connection failures, 504 for timeouts)
- Hop-by-hop headers (`connection`, `transfer-encoding`, etc.) are stripped in both directions via `RESTRICTED_HEADERS` and `RESPONSE_HOP_BY_HOP` constant sets
- `ForwardProxyServer` is the SOCKET-BOUND host: an accept loop on virtual threads (the same shape as the UPnP device HTTP host) that parses with the lego-flow `HttpProtocolCodec`, dispatches plain requests to the proxy, and serves CONNECT — the handler path cannot relay bytes (it returns a response), so the relay lives in the server: upstream `Socket` + `ConnectTunnel` between the client and upstream streams. One request per connection, `Connection: close`; the config's read timeout is applied to both the client and upstream sockets and doubles as the tunnel idle bound
- `ConnectTunnel` handles HTTPS tunneling: two virtual threads relay bytes bidirectionally between client and upstream server; when either direction hits EOF or an error it tears the tunnel down in BOTH directions (closes the peer relay's streams — without that, an upstream close parks the client-side read for the full socket timeout)
- `ProxyAccessControl` interface allows pluggable host-based allow/deny rules

### Reverse Proxy Layer
- `ReverseProxy` matches incoming paths to `ProxyRoute` definitions (longest-prefix-first), selects a `BackendServer` via `LoadBalancer`, rewrites headers, and forwards
- `LoadBalancer` interface with `RoundRobinBalancer` (weighted) and `LeastConnectionsBalancer` implementations
- `HealthChecker` runs periodic checks against backends using a `ScheduledExecutorService`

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
    J --> K["Forward to upstream via JDK HttpClient"]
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
- `ForwardProxy.simulateUpstreamRequest()` -- override for custom upstream communication (default uses `java.net.http.HttpClient`)
- `ReverseProxy.setRequestForwarder()` -- custom backend communication

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../../../doc/ARCHITECTURE.md) | [Root README](../../../README.md)
