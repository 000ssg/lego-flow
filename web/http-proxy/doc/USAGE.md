# web/http-proxy — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — proxy handlers built over the web/http
client/server; filters, error handling, caching, and cluster health are
composed, not subclassed.

## Entry Points

| Class | Role |
|-------|------|
| `ProxyHandler` | Core forward/reverse proxy request handling |
| `ProxyFilter` | Interception stage (rewrites, auth, logging) |
| `ProxyHeaders` | Hop-by-hop header stripping/insertion per RFC 7230 |
| `ProxyErrorHandler` | Upstream failure → client response mapping |
| `ProxyCacheStore` / `ProxyCacheConfig` | Response caching with TTL/invalidation |
| `ClusterHealthMonitor` / `ProxyClusterConfig` | Upstream pool health + load-balancing config |

## Scenarios

### Reverse proxy with caching

Compose `ProxyHandler` + a `ProxyFilter` (rewrites) + `ProxyCacheStore`
— cacheable responses are served from the store, misses go upstream
(`CachingProxyDemo`).

### Load-balanced forward proxy with health checks

`ProxyHandler` + `ClusterHealthMonitor` over a `ProxyClusterConfig`
upstream pool — unhealthy upstreams are ejected and re-admitted on
recovery (`LoadBalancedProxyDemo`, `HealthEvent` drives the transitions).

### Forward proxy on a socket

`ForwardProxyServer` binds the transport-agnostic `ForwardProxy` to a
real port (ephemeral with port 0; `getPort()` resolves the actual
binding after `start()`). Plain requests are forwarded to the upstream
named by the request; CONNECT requests are tunnelled (upstream socket +
the `ConnectTunnel` bidirectional relay). The configuration's read
timeout bounds the tunnel idle time.

## Demos

In the `demos` module (`ssg.legoflow.http.proxy.demo`): `SimpleForwardProxyDemo`,
`ReverseProxyDemo`, `CachingProxyDemo`, `LoadBalancedProxyDemo`,
`DemoHttpProxyAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
