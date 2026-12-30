# Lego Flow HTTP Proxy

![Version](https://img.shields.io/badge/version-0.1.0-SNAPSHOT-blue)
![JDK](https://img.shields.io/badge/JDK-25-orange)
![Tests](https://img.shields.io/badge/Tests-256-brightgreen)
![License](https://img.shields.io/badge/License-MIT-green)

HTTP forward and reverse proxy module for the Lego Flow framework. Plugs into the existing HTTP server/client infrastructure via `HttpRequestHandler` and `HttpRouter`.

## Features

### Forward Proxy
- Plain HTTP request forwarding with URI rewriting — the upstream leg is the lego-flow `HttpClient` (socket branch, a real TCP exchange), so the whole client → proxy → origin chain runs on lego components
- HTTPS tunneling via CONNECT method with bidirectional byte relay (the relay lives in the SERVER path; the handler-path CONNECT is an explicitly marked STUB decision answer)
- Configurable access control (allowlist/denylist)
- Via header per RFC 7230 section 5.7.1
- X-Forwarded-For/Proto/Host support
- Pluggable request/response filters
- **ForwardProxyServer** — socket-bound host for the forward proxy: drives the shared `HttpExchangeCore` exchange steps (the same core the base http hosts run), serves plain HTTP through the proxy, and runs the CONNECT relay on a real socket (live-verified against nginx in the `interop-web` interop group — curl client AND lego client roles)
- `https://` absolute-form targets get an explicit 502 ("TLS upstream not supported — use CONNECT"), not a guess — TLS rides the CONNECT tunnel

### Reverse Proxy
- Path-based routing to backend servers — the backend leg is the lego-flow `HttpClient` (a real TCP exchange to each backend)
- Load balancing: round-robin (weighted) and least-connections
- Periodic backend health checking — the default probe is a real HTTP GET to the backend (healthy = status < 400); inert until the caller starts it
- Host header rewriting with X-Forwarded-* headers
- Path prefix stripping
- WebSocket upgrade — explicitly marked STUB (answers 101 without relaying; a real WebSocket proxy needs a server-path tunnel)
- Query string preservation

### Caching Proxy
- Cache-Control, Expires, ETag, Last-Modified support
- Conditional requests (If-None-Match, If-Modified-Since)
- Cache invalidation on PUT/POST/DELETE
- In-memory LRU cache with size/entry limits
- Pluggable cache storage interface
- Configurable included/excluded paths

### Authentication
- HTTP Basic proxy authentication (RFC 7235 section 4.3-4.4)
- Proxy-Authorization / Proxy-Authenticate headers
- 407 Proxy Authentication Required handling

## Quick Start

### Forward Proxy
```java
var config = new ForwardProxyConfig();
config.setProxyName("my-proxy");
var accessControl = ProxyAccessControl.allowHosts(Set.of("example.com"));
var proxy = new ForwardProxy(config, accessControl);
HttpResponse response = proxy.handleRequest(request);
```

### Reverse Proxy
```java
var config = new ReverseProxyConfig();
var proxy = new ReverseProxy(config);
proxy.addRoute(new ProxyRoute("/api",
    List.of(new BackendServer("backend1", 8081), new BackendServer("backend2", 8082)),
    new RoundRobinBalancer(), true));
HttpResponse response = proxy.handleRequest(request);
```

### Caching Proxy
```java
var cachingProxy = new CachingProxy(reverseProxy,
    new InMemoryProxyCacheStore(10000, 64 * 1024 * 1024),
    new ProxyCacheConfig());
HttpResponse response = cachingProxy.handleRequest(request);
```

### Integration with HttpRouter
```java
var handler = ProxyHandler.forReverseProxy(reverseProxy);
router.route("/api", HttpMethod.GET, handler);
```

## Module Dependencies

- `lego-flow-blocks` -- core DP/DF framework
- `lego-flow-service` -- service lifecycle
- `lego-flow-http` -- HTTP protocol implementation

## Test Coverage

256 tests across 20 test classes covering forward proxy (the real lego-flow `HttpClient` upstream leg — loopback chains and `interop-web` vs nginx), reverse proxy, chain integration tests (combined http ↔ http-proxy wiring: lego client → proxy server/edge → live backends), load balancing, health checking (real-probe pins), caching, authentication, headers, filters, error handling, CONNECT tunneling, and integration demos including comprehensive `DemoHttpProxyAll`.

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Web Module README](../README.md) | [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
