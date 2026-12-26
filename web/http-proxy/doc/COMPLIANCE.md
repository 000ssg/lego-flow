# HTTP Proxy Module — RFC Compliance

## Specifications Covered

- **RFC 7230** — HTTP/1.1 Message Syntax and Routing (§5.7 Message Forwarding)
- **RFC 7231** — HTTP/1.1 Semantics and Content (§4.3.6 CONNECT Method)
- **RFC 7232** — HTTP/1.1 Conditional Requests (ETags, Last-Modified)
- **RFC 7234** — HTTP/1.1 Caching (Cache-Control directives)
- **RFC 7235** — HTTP/1.1 Authentication (§4.3–4.4 Proxy Auth)
- **RFC 7617** — HTTP Basic Authentication (Base64 credentials)

## Compliance Matrix

### RFC 7230 — Message Forwarding

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| §5.7.1 | Via header appended in `<protocol-version> <pseudonym>` format | ✅ Implemented | `ProxyHeadersTest` |
| §5.7.1 | Via header added by ForwardProxy when `addViaHeader` config is true | ✅ Implemented | `ForwardProxyTest` |
| §5.7.1 | Via header added by ReverseProxy when `addViaHeader` config is true | ✅ Implemented | `ReverseProxyTest` |
| §5.7.1 | Multiple proxy hops accumulate comma-separated Via entries | ✅ Implemented | `ProxyHeadersTest` |
| §5.7.1 | Via header applied to both request and response | ✅ Implemented | `ProxyHeadersTest` |
| §5.7 | `Proxy-Authorization` stripped before forwarding (hop-by-hop) | ✅ Implemented | `ProxyHeadersTest` |
| §5.7 | `Proxy-Connection` stripped before forwarding (hop-by-hop) | ✅ Implemented | `ProxyHeadersTest` |
| §5.7 | `TE` stripped before forwarding (hop-by-hop) | ✅ Implemented | `ProxyHeadersTest` |
| §5.7 | `Trailer` stripped before forwarding (hop-by-hop) | ✅ Implemented | `ProxyHeadersTest` |
| §5.7 | `Transfer-Encoding` stripped by forward proxy (hop-by-hop) | ✅ Implemented | `ForwardProxyTest` |
| §5.7 | `Upgrade` stripped by forward proxy (hop-by-hop) | ✅ Implemented | `ForwardProxyTest` |

### De Facto Forwarding Headers (X-Forwarded-*)

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| De facto | `X-Forwarded-For`: client IP chain appended on each hop | ✅ Implemented | `ProxyHeadersTest` |
| De facto | `X-Forwarded-Proto`: original protocol (http/https) | ✅ Implemented | `ProxyHeadersTest` |
| De facto | `X-Forwarded-Host`: original Host header value | ✅ Implemented | `ProxyHeadersTest` |
| De facto | `X-Real-IP`: original client IP | ✅ Implemented | `ProxyHeadersTest` |

### RFC 7235 — Proxy Authentication

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| §4.3 | `Proxy-Authenticate` header in 407 response with `Basic realm="..."` | ✅ Implemented | `ProxyAuthHandlerTest` |
| §4.4 | `Proxy-Authorization: Basic <credentials>` header validation | ✅ Implemented | `BasicProxyAuthTest` |
| §4.4 | Base64-encoded `username:password` decoding per RFC 7617 | ✅ Implemented | `BasicProxyAuthTest` |
| §4.4 | Passwords containing colons are supported | ✅ Implemented | `BasicProxyAuthTest` |
| §4.3–4.4 | Full 407 challenge/response authentication flow | ✅ Implemented | `ProxyAuthHandlerTest`; **live** in the `interop-web` interop vs nginx in BOTH client roles (`HttpProxyInteropTest` with curl, `HttpProxyCombinedInteropTest.testLegoClientUnauthorizedGets407ThenPasses` with the lego client) and loopback in `ForwardProxyChainIntegrationTest` |

### RFC 7234 — HTTP Caching

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| §5.2.1.4 | `no-cache` directive: bypasses cache, forwards to upstream | ✅ Implemented | `CachingProxyTest` |
| §5.2.1.5 | `no-store` directive: response not cached | ✅ Implemented | `CachingProxyTest` |
| §5.2.1.1 | `max-age=N` directive: sets cache TTL to N seconds | ✅ Implemented | `CachingProxyTest` |
| §5.2.2.6 | `private` directive: not cached unless `cachePrivate` config is true | ✅ Implemented | `CachingProxyTest` |
| §4 | `POST`, `PUT`, `DELETE`, `PATCH` invalidate corresponding GET cache entry | ✅ Implemented | `CachingProxyTest` |

### RFC 7232 — Conditional Requests

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| §2.3 | `ETag` / `If-None-Match` entity tag comparison for cache validation | ✅ Implemented | `CachingProxyTest` |
| §2.2 | `Last-Modified` / `If-Modified-Since` timestamp comparison | ✅ Implemented | `CachingProxyTest` |
| §4.1 | Returns `304 Not Modified` when conditions match | ✅ Implemented | `CachingProxyTest` |

### RFC 7231 — CONNECT Method

CONNECT is served on a real socket by `ForwardProxyServer` (guard checks →
upstream connect → `200 Connection Established` → the `ConnectTunnel`
relay). The handler-level `ForwardProxy.handleConnect` is an explicit
STUB for the router integration — a decision answer (200 + tunnel
counter) that CANNOT relay bytes; it is marked STUB and must never be
read as a working tunnel.

| Section | Requirement | Status | Verification |
|---------|-------------|--------|--------------|
| §4.3.6 | Forward proxy handles CONNECT for HTTPS tunneling | ✅ Implemented | `ForwardProxyServer.handleConnect` (auth + access-control checks mirror `ForwardProxy.handleRequest`); **live-verified** in the `interop-web` interop (`HttpProxyInteropTest.testConnectTunnelRelaysToNginx`) |
| §4.3.6 | Responds with `200 Connection Established` | ✅ Implemented | `ForwardProxyServerTest` (loopback E2E) + live interop (raw socket reads the 200 before the first relayed byte) |
| §4.3.6 | Bidirectional byte relay via virtual threads (`ConnectTunnel`) | ✅ Implemented | relay unit: `ConnectTunnelTest`; loopback E2E both directions: `ForwardProxyServerTest.testConnectRelaysBothDirections`; **live**: the interop drives a real HTTP exchange through the tunnel to the live nginx origin. EOF in either direction tears the tunnel down in both (the finishing relay closes the peer's streams — without that the upstream close parks the client-side read for the full socket timeout) |
| §4.3.6 | Tunnel lifetime bounded by configurable idle timeout | ✅ Implemented | `ForwardProxyServer` applies the proxy config's read timeout to the client AND upstream sockets; a blocked relay read outlasting it raises `SocketTimeoutException`, which tears the tunnel down in both directions |

## Test Coverage Summary
- Total module tests: 256
- Key test classes: `ProxyHeadersTest`, `ForwardProxyTest`, `ForwardProxyServerTest` (socket-bound E2E incl. the CONNECT relay), `ForwardProxyChainIntegrationTest` + `ReverseProxyChainIntegrationTest` (the combined http ↔ http-proxy wiring — lego client → proxy server/edge → live lego backends, no seam overrides), `ReverseProxyTest` (real-backend-leg routing pins), `ConnectTunnelTest`, `BasicProxyAuthTest`, `ProxyAuthHandlerTest`, `CachingProxyTest`, `InMemoryProxyCacheStoreTest`, `LoadBalancerTest`, `HealthCheckerTest` (real-probe pins), `ProxyFilterTest`, `ProxyErrorHandlerTest`, `ProxyAccessControlTest`, `ProxyHandlerTest`
- Per the root Stub & Prototype Discipline: the forward upstream and reverse backend legs are REAL (lego `HttpClient`); the handler-path CONNECT and the WebSocket upgrade answer are explicitly marked STUBs and are pinned only by tests whose names say so
