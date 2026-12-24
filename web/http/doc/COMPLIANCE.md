# HTTP/1.1 Compliance Report

## Specifications Covered
- RFC 2616 — Hypertext Transfer Protocol -- HTTP/1.1 (original)
- RFC 7230 — HTTP/1.1: Message Syntax and Routing
- RFC 7231 — HTTP/1.1: Semantics and Content
- RFC 7232 — HTTP/1.1: Conditional Requests
- RFC 7233 — HTTP/1.1: Range Requests
- RFC 7234 — HTTP/1.1: Caching
- RFC 7235 — HTTP/1.1: Authentication
- RFC 6455 — The WebSocket Protocol
- RFC 6797 — HTTP Strict Transport Security (HSTS)

## Compliance Matrix

**Verification levels** — `live`: a real request/response exchange over
TCP (loopback E2E in the module, or the `interop-web` group against
nginx). `unit`: isolated codec/handler tests.

### RFC 7230 — Message Syntax and Routing

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | Client/server messaging model | ✅ Implemented | live: `HttpClientSocketTest` (loopback E2E), `HttpServerHostTest` (raw-socket client), the `interop-web` group (`HttpInteropTest` lego client → nginx); unit: `HttpServerTest`, `HttpClientTest` |
| §2.6 | Protocol versioning (HTTP/1.0, HTTP/1.1) | ✅ Implemented | `HttpVersion` enum with parse; `HttpProtocolCodecTest` |
| §2.7 | Uniform Resource Identifiers (URI in request line) | ✅ Implemented | `HttpRequest` carries URI; `HttpRequestTest` |
| §3.1.1 | Request line format (method SP request-target SP HTTP-version CRLF) | ✅ Implemented | `HttpProtocolCodec.serializeRequest/parseRequest`; `HttpProtocolCodecTest` |
| §3.1.2 | Status line format (HTTP-version SP status-code SP reason-phrase CRLF) | ✅ Implemented | `HttpProtocolCodec.serializeResponse/parseResponse`; `HttpProtocolCodecTest` |
| §3.2 | Header fields (name: value CRLF) | ✅ Implemented | `HttpProtocolCodec.parseHeaders/appendHeaders`; `HttpHeadersTest` |
| §3.2.2 | Field order and combining multiple values | ✅ Implemented | `HttpHeaders.add/getAll`; `HttpHeadersTest` |
| §3.3 | Message body presence and framing | ✅ Implemented | Body carried as `ByteBuffer`; `HttpRequestTest`, `HttpResponseTest` |
| §3.3.1 | Transfer-Encoding (chunked) | ✅ Implemented | `ChunkedCodec` with ENCODE/DECODE; `ChunkedCodecTest` |
| §3.3.2 | Content-Length | ✅ Implemented | `FixedLengthCodec`; `FixedLengthCodecTest`; the client sets `Content-Length` when the request body has no delimitation (a body without one is truncated at the header end by the server-side reader) — live: `HttpClientSocketTest.testPostBodyRoundTrip` |
| §3.3.3 | Message body length determination (close-delimited) | ✅ Implemented | `CloseDelimitedCodec` with framing determination; `CloseDelimitedCodecTest` |
| §5.7 | Message forwarding (proxies) | ✅ Implemented | Provided by the `web/http-proxy` add-on module: `ForwardProxy`/`ForwardProxyServer` (absolute-form → origin-form rewriting, `Via` per §5.7.1) and `ReverseProxy` on the base-http hosts via `ProxyHandler`, the shared `HttpExchangeCore` driving all three; live: `HttpProxyInteropTest` + `HttpProxyCombinedInteropTest` (interop-web, vs nginx), `ForwardProxyChainIntegrationTest`/`ReverseProxyChainIntegrationTest` |
| §6.1 | Connection management (keep-alive) | ✅ Implemented | `ConnectionManager.isKeepAlive`; `ConnectionManagerTest` |
| §6.3 | Persistence (default keep-alive for HTTP/1.1) | ✅ Implemented | Default true in `ConnectionManager.isKeepAlive`; `KeepAliveDemoTest` |
| §6.3.2 | HTTP pipelining | ✅ Implemented | `PipeliningHandler` with FIFO ordering; `PipeliningHandlerTest` |
| §6.5 | Connection close signaling | ✅ Implemented | `Connection: close` header handling; `ConnectionManagerTest`; the client requests it on every request and `HttpServerHost` answers with it (one request per connection) — live: `HttpClientSocketTest`, `HttpServerHostTest` |
| §6.7 | Upgrade mechanism | ✅ Implemented | `UpgradeHandler`; `UpgradeHandlerTest` |

### RFC 7231 — Semantics and Content

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.1 | Request methods overview | ✅ Implemented | `HttpMethod` enum: GET, HEAD, POST, PUT, DELETE, OPTIONS, TRACE, CONNECT, PATCH |
| §4.3.1 | GET method | ✅ Implemented | `HttpRouterTest`, `SimpleServerClientDemoTest` |
| §4.3.2 | HEAD method | ✅ Implemented | `HttpMethod.HEAD` defined; routing supported |
| §4.3.3 | POST method | ✅ Implemented | `UserManagementDemoTest` |
| §4.3.4 | PUT method | ✅ Implemented | `UserManagementDemoTest` |
| §4.3.5 | DELETE method | ✅ Implemented | `UserManagementDemoTest` |
| §4.3.6 | CONNECT method (HTTP tunnel) | ✅ Implemented | `ConnectHandler` with authority parsing, host filtering, tunnel callback; `ConnectHandlerTest` |
| §4.3.7 | OPTIONS method (auto-generate Allow) | ✅ Implemented | `HttpRouter` auto-generates Allow header with all supported methods; `OptionsTraceTest` |
| §4.3.8 | TRACE method (request reflection) | ✅ Implemented | `HttpRouter` reflects request-line and headers as message/http; `OptionsTraceTest` |
| §5.1.1 | Expect: 100-continue | ✅ Implemented | `ExpectContinueHandler` with 100/417 responses; `ExpectContinueHandlerTest` |
| §5.3 | Content negotiation (Accept, Accept-Encoding, Accept-Language) | ✅ Implemented | `ContentNegotiator` with media type, encoding, language; `ContentNegotiatorTest`, `ContentNegotiationDemoTest` |
| §5.3.1 | Quality values (q=) | ✅ Implemented | `QualityValue` parsing and sorting; `QualityValueTest` |
| §5.3.2 | Accept header | ✅ Implemented | `ContentNegotiator.negotiateMediaType`; `ContentNegotiatorTest` |
| §5.3.4 | Accept-Encoding header | ✅ Implemented | `ContentNegotiator.negotiateEncoding`; `ContentEncodingCodecTest` |
| §5.3.5 | Accept-Language header | ✅ Implemented | `ContentNegotiator.negotiateLanguage`; `ContentNegotiatorTest` |
| §6 | Response status codes (1xx-5xx) | ✅ Implemented | `HttpStatus` enum with all standard codes including 308; `HttpStatusTest` |
| §6.4 | Redirection (3xx) with client redirect following | ✅ Implemented | `RedirectHandler` with 301/302/303/307/308 support, method changes, configurable max redirects; `RedirectHandlerTest` |
| §7.1.1 | Date header auto-generation | ✅ Implemented | `DateHeaderGenerator` with RFC 1123 format; `DateHeaderGeneratorTest` |
| §7.1.2 | Location header (redirect handling) | ✅ Implemented | `RedirectHandler.resolveRedirectUri` with absolute/relative URI resolution; `RedirectHandlerTest` |
| §7.4 | Product tokens (Server, User-Agent) | ✅ Implemented | `ProductToken`; `ProductTokenTest` |

### RFC 7232 — Conditional Requests

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.3 | ETag header | ✅ Implemented | `EntityTag` with strong/weak comparison; `EntityTagTest` |
| §3.1 | If-Match (full precondition evaluation with 412) | ✅ Implemented | `PreconditionEvaluator.evaluateIfMatch` with strong comparison, wildcard, multiple tags; `PreconditionEvaluatorTest` |
| §3.2 | If-None-Match | ✅ Implemented | `CacheValidator.validateETag` and `PreconditionEvaluator.evaluateIfNoneMatch`; `CacheValidatorTest`, `PreconditionEvaluatorTest` |
| §3.3 | If-Modified-Since | ✅ Implemented | `CacheValidator.validateLastModified`; `CacheValidatorTest` |
| §4.1 | 304 Not Modified | ✅ Implemented | `CacheValidator.notModifiedResponse`; `CacheValidatorTest`, `CachingDemoTest` |

### RFC 7233 — Range Requests

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | Byte ranges (Range header) | ✅ Implemented | `ByteRangeHandler.parseRangeHeader`; `ByteRangeHandlerTest` |
| §2.2 | If-Range header handling | ✅ Implemented | `IfRangeHandler` with ETag and date matching, strong comparison; `IfRangeHandlerTest` |
| §3.1 | Byte range specs (first-last, suffix, prefix) | ✅ Implemented | `ByteRangeHandler` handles all three formats; `ByteRangeHandlerTest` |
| §4.1 | 206 Partial Content | ✅ Implemented | `HttpStatus.PARTIAL_CONTENT`; `ByteRangeDemoTest` |
| §4.2 | Content-Range header | ✅ Implemented | `ByteRangeHandler.formatContentRange`; `ByteRangeHandlerTest` |
| §4.3 | Multipart/byteranges response | ✅ Implemented | `MultipartByteRangeHandler` with boundary generation, multipart body building/parsing; `MultipartByteRangeHandlerTest` |
| §4.4 | 416 Range Not Satisfiable | ✅ Implemented | `ByteRangeHandler.isRangeSatisfiable`; `ByteRangeHandlerTest` |

### RFC 7234 — Caching

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §5.2 | Cache-Control directives | ✅ Implemented | `CacheControl` parses all directives (no-cache, no-store, max-age, s-maxage, must-revalidate, public, private, no-transform, proxy-revalidate); `CacheControlTest` |
| §5.2.1 | Request Cache-Control directives | ✅ Implemented | `CacheControl.parse`; `CacheControlTest` |
| §5.2.2 | Response Cache-Control directives | ✅ Implemented | `CacheControl.parse` and `toString`; `CacheControlTest` |
| §5.3 | Expires header handling | ✅ Implemented | `ExpiresHandler` with parsing, freshness checking, Cache-Control priority; `ExpiresHandlerTest` |
| §4 | Constructing responses from caches | ✅ Implemented | `InMemoryResponseCache`; `InMemoryResponseCacheTest` |
| §4.3 | Validation (conditional requests) | ✅ Implemented | `CacheValidator`; `CacheValidatorTest` |

### RFC 7235 — Authentication

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | WWW-Authenticate / 401 | ✅ Implemented | `AuthorizationHandler.unauthorizedResponse`; `AuthorizationHandlerTest`; live both roles in the `interop-web` group — lego server (`HttpServerHost` + `AuthMiddleware` + `BasicAuthScheme`) challenged by curl, and the lego client presenting `Authorization: Basic` to nginx `auth_basic` (`HttpAuthInteropTest`) |
| §4.1 | Authorization header parsing/handling | ✅ Implemented | `AuthorizationHandler` with Basic/Bearer parsing, encoding, decoding; `AuthorizationHandlerTest` |
| §4.4 | Proxy-Authenticate / 407 | ✅ Implemented | Provided by the `web/http-proxy` add-on module: `BasicProxyAuth.createChallenge` answers 407 with `Proxy-Authenticate: Basic realm="..."`, `Proxy-Authorization` verified on retry (RFC 7617); live: `HttpProxyInteropTest` + `HttpProxyCombinedInteropTest` (interop-web, vs nginx — curl and lego client roles) |

### RFC 6455 — The WebSocket Protocol

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.1 | Client opening handshake | ✅ Implemented | `WebSocketHandshake.isWebSocketUpgrade`; `WebSocketHandshakeTest` |
| §4.2 | Server opening handshake | ✅ Implemented | `WebSocketHandshake.createHandshakeResponse`; `WebSocketHandshakeTest` |
| §4.2.2 | Sec-WebSocket-Accept key generation (SHA-1 + GUID) | ✅ Implemented | `WebSocketHandshake.generateAcceptKey`; `WebSocketHandshakeTest` |
| §5.1 | Frame format (FIN, opcode, mask, payload length) | ✅ Implemented | `WebSocketFrameCodec.encodeFrame/decodeFrame`; `WebSocketFrameCodecTest` |
| §5.2 | Frame encoding (7-bit, 16-bit, 64-bit payload lengths) | ✅ Implemented | All three length encodings in `WebSocketFrameCodec`; `WebSocketFrameCodecTest` |
| §5.3 | Masking (client-to-server frames) | ✅ Implemented | XOR masking in `WebSocketFrameCodec`; `WebSocketFrameCodecTest` |
| §5.5.1 | Close frame | ✅ Implemented | `WebSocketOpCode` includes CLOSE; `WebSocketSessionTest` |
| §5.5.2 | Ping frame | ✅ Implemented | `WebSocketOpCode.PING`; `WebSocketSessionTest` |
| §5.5.3 | Pong frame | ✅ Implemented | `WebSocketOpCode.PONG`; `WebSocketSessionTest` |
| §5.6 | Data frames (text, binary) | ✅ Implemented | `WebSocketOpCode.TEXT/BINARY`; `WebSocketSessionTest` |
| §7 | Full close handshake with status codes (1000-4999) | ✅ Implemented | `WebSocketCloseCode` enum, `WebSocketSession` with CloseState machine, `WebSocketFrame.close(code, reason)`; `WebSocketCloseCodeTest`, `WebSocketCloseHandshakeTest` |
| §9.1 | WebSocket version negotiation (version 13) | ✅ Implemented | `Sec-WebSocket-Version: 13` checked in handshake; `WebSocketHandshakeTest` |
| §11.5 | WebSocket subprotocol negotiation | ✅ Implemented | `WebSocketSubprotocol` with parsing, negotiation, response setting; `WebSocketSubprotocolTest` |
| §11.6 | WebSocket extensions negotiation (permessage-deflate) | ✅ Implemented | `WebSocketExtension` with parameter parsing, negotiation, permessage-deflate factory; `WebSocketExtensionTest` |

### RFC 6797 — HTTP Strict Transport Security (HSTS)

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §6.1 | Strict-Transport-Security header | ✅ Implemented | `HstsPolicy`; `HstsPolicyTest` |
| §6.1.1 | max-age directive | ✅ Implemented | `HstsPolicyTest` |
| §6.1.2 | includeSubDomains directive | ✅ Implemented | `HstsPolicyTest` |

## Known Limitations
- Proxying lives in the separate `web/http-proxy` add-on (this module supplies the exchange core and the hosts/clients it rides); the add-on's WebSocket upgrade and handler-path CONNECT are explicitly marked STUBs (the real CONNECT relay is the server path) — see `web/http-proxy/doc/COMPLIANCE.md`
- Forward-proxy upstreams are plain HTTP over the lego client; TLS upstreams ride the CONNECT tunnel (an `https://` absolute-form target gets an explicit 502, not a guess)
- SSL/TLS is modeled (`SslFilter`, `SslHandshakeHandler`, `SslConfig`) but delegates to JDK SSLEngine; not a from-scratch TLS implementation

## Test Coverage Summary
- Total module tests: 644
- Key unit test classes: `HttpProtocolCodecTest`, `HttpRequestTest`, `HttpResponseTest`, `HttpStatusTest`, `HttpHeadersTest`, `ChunkedCodecTest`, `FixedLengthCodecTest`, `CloseDelimitedCodecTest`, `ByteRangeHandlerTest`, `IfRangeHandlerTest`, `MultipartByteRangeHandlerTest`, `ContentNegotiatorTest`, `CacheControlTest`, `CacheValidatorTest`, `ExpiresHandlerTest`, `PreconditionEvaluatorTest`, `InMemoryResponseCacheTest`, `AuthorizationHandlerTest`, `ConnectionManagerTest`, `PipeliningHandlerTest`, `UpgradeHandlerTest`, `WebSocketHandshakeTest`, `WebSocketFrameCodecTest`, `WebSocketSessionTest`, `WebSocketCloseCodeTest`, `WebSocketCloseHandshakeTest`, `WebSocketSubprotocolTest`, `WebSocketExtensionTest`, `HstsPolicyTest`, `SslFilterTest`, `SslHandshakeHandlerTest`, `HttpRouterTest`, `HttpServerTest`, `HttpClientTest`, `HttpClientSocketTest`, `HttpServerHostTest`, `SocketHttpTransportTest`, `RedirectHandlerTest`, `ConnectHandlerTest`, `OptionsTraceTest`, `DateHeaderGeneratorTest`, `ExpectContinueHandlerTest`
- Key demo test classes: `SimpleServerClientDemoTest`, `UserManagementDemoTest`, `ChunkedTransferDemoTest`, `ByteRangeDemoTest`, `CachingDemoTest`, `CompressionDemoTest`, `ContentNegotiationDemoTest`, `KeepAliveDemoTest`, `WebSocketDemoTest`, `SecureServerDemoTest`, `StaticContentDemoTest`
- Sections fully covered: Message syntax (RFC 7230), Semantics (RFC 7231), Conditional requests (RFC 7232), Byte ranges (RFC 7233), Caching (RFC 7234), Authentication (RFC 7235 partial), WebSocket (RFC 6455), HSTS (RFC 6797)
