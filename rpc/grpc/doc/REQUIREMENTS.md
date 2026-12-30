# gRPC Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 298
- **Dependencies**: web/http (HttpHeaders)
- **Standards**: gRPC over HTTP/2 (https://grpc.io/docs/), Protocol Buffers Encoding (https://protobuf.dev/programming-guides/encoding/)

---

## Requirements

### Protobuf Wire Format

1. Encode and decode varint (LEB128) for int32, int64, uint32, uint64, bool, enum
2. Encode and decode zigzag encoding for sint32, sint64
3. Encode and decode fixed-width 32-bit fields (fixed32, sfixed32, float) in little-endian
4. Encode and decode fixed-width 64-bit fields (fixed64, sfixed64, double) in little-endian
5. Encode and decode length-delimited fields (string, bytes, embedded messages)
6. Encode and decode repeated fields (both unpacked and packed encoding)
7. Encode and decode map fields (as repeated key-value message entries with field 1 = key, field 2 = value)
8. Support oneof fields with group index tracking
9. Support nested message fields with recursive encode/decode
10. Provide schema-less encoding/decoding (wire types inferred from FieldValue subtypes)
11. Provide schema-aware encoding/decoding using MessageDescriptor

### Runtime Descriptors

1. `FieldDescriptor` record with field number, name, type, repeated/packed flags, map key/value, message descriptor, oneof index
2. `MessageDescriptor` with builder pattern, field lookup by number and by name, oneof group support
3. `ServiceDescriptor` with builder pattern, method lookup by name, full name and simple name accessors
4. `MethodDescriptor` record with full method name, service name, method name, call type, request/response descriptors
5. Factory methods on FieldDescriptor: `scalar()`, `repeated()`, `message()`, `repeatedMessage()`, `map()`, `oneof()`, `oneofMessage()`
6. Factory methods on MethodDescriptor: `unary()`, `serverStreaming()`, `clientStreaming()`, `bidiStreaming()`

### Field Value System

1. Sealed `FieldValue` interface with record subtypes: `VarintValue`, `Fixed64Value`, `Fixed32Value`, `BytesValue`, `RepeatedValue`, `MapValue`, `MessageValue`
2. `ProtoMessage` as mutable `LinkedHashMap<Integer, FieldValue>` with typed getters and setters
3. Convenience methods: `setString()`, `setDouble()`, `setFloat()`, `setBool()`, `setMessage()`, `setRepeated()`, `setMap()` and corresponding getters
4. `fieldNumbers()`, `has()`, `fieldCount()`, `toMap()` for introspection

### gRPC Frame Codec

1. Encode messages into gRPC length-prefixed frames: 1-byte compressed flag + 4-byte big-endian length + data
2. Decode single frames and all frames from ByteBuffer
3. Support compressed frames with gzip and deflate encoding
4. Enforce maximum message size (default 4 MB)
5. Return null on insufficient data (partial frame) for streaming-friendly decoding
6. `decompressIfNeeded()` for transparent decompression based on frame compressed flag

### gRPC Headers and Trailers

1. Construct HTTP/2 request headers: `:method=POST`, `:path`, `:scheme`, `:authority`, `content-type=application/grpc`, `te=trailers`, `grpc-encoding`, `grpc-timeout`
2. Construct HTTP/2 response headers: `:status=200`, `content-type=application/grpc`, `grpc-encoding`
3. Construct trailers: `grpc-status`, `grpc-message` (percent-encoded)
4. Extract status and message from trailers
5. Extract custom metadata from headers (excluding gRPC-specific and pseudo-headers)
6. Validate gRPC content type (`application/grpc`, `application/grpc+proto`, `application/grpc+*`)
7. Percent-encode and percent-decode status messages per gRPC specification

### gRPC Status Codes

1. Implement all 17 status codes: OK (0) through UNAUTHENTICATED (16)
2. Lookup by code value (`fromCode()`)
3. Convenience methods: `isOk()`, `isError()`
4. `StatusException` carrying status code, message, and trailing metadata

### gRPC Timeout

1. Parse and encode `grpc-timeout` header: `<value><unit>` format
2. Support all 6 timeout units: nanoseconds (n), microseconds (u), milliseconds (m), seconds (S), minutes (M), hours (H)
3. Convert to/from `java.time.Duration`
4. Factory methods: `ofSeconds()`, `ofMillis()`, `fromDuration()`, `parse()`

### Compression

1. Support identity (no compression), gzip, and deflate encodings
2. Transparent compression/decompression in frame codec
3. Encoding negotiation via `grpc-encoding` header

### Metadata

1. Case-insensitive key-value map with multi-value support
2. String metadata keys (must not end with `-bin`)
3. Binary metadata keys (must end with `-bin`, values base64-encoded)
4. Typed `MetadataKey<T>` sealed interface with `StringKey` and `BinaryKey` records
5. Merge support for combining metadata from multiple sources
6. Put (replace), add (append), get (first), getAll, remove, containsKey operations

### Server

1. `GrpcServer` with `GrpcServiceRegistry` for service and handler registration
2. Dispatch requests by path to appropriate handler based on method type
3. Support all four call types: unary, server streaming, client streaming, bidi streaming
4. Server interceptor chain (applied before handler invocation)
5. Decode single request frame (unary, server streaming) or multiple frames (client streaming, bidi streaming)
6. Encode response frames with optional compression
7. Return `ServerCallResult` with status, message, metadata, trailers, and response frames
8. Thread-safe service registry using `ConcurrentHashMap`
9. Error handling: `StatusException` mapped to appropriate gRPC status; unexpected exceptions mapped to `INTERNAL`

### Client

1. `GrpcChannel` with loopback mode (dispatch to `GrpcServer`) and remote mode (HTTP/2 frame-based transport)
2. Remote mode uses paired HTTP/2 connections with HPACK header compression, proper gRPC pseudo-headers, and length-prefixed protobuf framing
3. Remote mode constructs HEADERS frame (`:method=POST`, `:path`, `content-type=application/grpc`, `te=trailers`) and DATA frame (gRPC-framed protobuf) per the gRPC-over-HTTP/2 specification
4. Remote mode processes response HEADERS, DATA, and trailer frames to extract response messages and gRPC status
5. `GrpcStub` wrapping channel + service descriptor with method resolution by name
6. `ClientCall` for request encoding, response decoding, and trailer processing
7. `CallOptions` for timeout, encoding, metadata, authority, and max response size
8. Client interceptor chain
9. Support all four call types via `GrpcStub` and `GrpcChannel` in both loopback and remote modes
10. Channel shutdown with closed state tracking

### Demo Services

1. `CalculatorService` -- unary RPCs: add, multiply, divide (with division-by-zero error handling)
2. `FileDownloadService` -- server streaming: chunked file download with simulated content
3. `UploadService` -- client streaming: upload chunks with CRC32 checksum response
4. `ChatService` -- bidi streaming: echo + system notification per incoming message

---

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)

---

**Last Updated**: 2026-07-07

---

## Commit: (planned) — gRPC Cluster Resolver + Load Balancer (Phase 4)

### Original Request
> "investigate cluster-related protocols and choose most popular for each cluster functionality (sharing state, workload balancing, discovery, optimized processing). Cover generic networking as well as HTTP-related activities (supporting web servers cluster). Create plan with reasonable split into phases."

### Reformulated Requirements
1. Define `AddressSource` — SPI for discovering gRPC backend addresses
2. Define `ClusterSubchannel` — represents a connection to one backend (with health state)
3. Define `HealthStatus` — enum for backend health (READY, NOT_SERVING, TRANSIENT_FAILURE, IDLE)
4. Define `GrpcLoadBalancer` — factory and SPI for load balancing strategies
5. Implement `RoundRobinBalancer` — even distribution across healthy backends
6. Implement `LeastRequestBalancer` — route to backend with fewest active requests
7. Implement `ConsistentHashBalancer` — session affinity via consistent hashing
8. Define `GrpcHealthChecker` — periodic health probe for backends
9. All balancers must filter out unhealthy backends
10. gRPC-over-HTTP/2 metadata must be preserved through load balancing

### Final Design Decisions
- **Package:** `ssg.legoflow.rpc.grpc.cluster` (extension to existing gRPC module)
- **Dependencies:** `network/cluster/core` for `ClusterNode` model
- **No external dependencies** — pure load balancing logic
- **Strategy pattern** — each balancer implements `GrpcLoadBalancer` SPI
- **Health-aware** — balancers receive `ClusterSubchannel` with health status
- **Consistent hashing** uses same `MurmurHash3` from cluster core

### Implementation Details
- `AddressSource.java` — SPI for backend address discovery
- `ClusterSubchannel.java` — immutable subchannel with node + health
- `HealthStatus.java` — enum: READY, NOT_SERVING, TRANSIENT_FAILURE, IDLE
- `GrpcLoadBalancer.java` — factory + SPI with `updateChannels()` and `select()`
- `RoundRobinBalancer.java` — atomic counter-based round robin
- `LeastRequestBalancer.java` — selects backend with minimum active requests
- `ConsistentHashBalancer.java` — consistent hash ring with configurable keys
- `GrpcHealthChecker.java` — periodic readiness probe via GRPC health check protocol

### Test Coverage
| Test Class | Coverage |
|-----------|----------|
| `AddressSourceTest` | SPI contract verification |
| `ClusterSubchannelTest` | Construction, equality, health transitions |
| `HealthStatusTest` | Enum values, toString |
| `GrpcLoadBalancerTest` | Factory methods, SPI compliance |
| `RoundRobinBalancerTest` | Even distribution, unhealthy exclusion |
| `LeastRequestBalancerTest` | Active request tracking, dynamic balancing |
| `ConsistentHashBalancerTest` | Key→backend mapping, consistency |
| `GrpcHealthCheckerTest` | Health probe scheduling, state transitions |
| **Tests added**: 8 (in `rpc/grpc/src/test/java/.../cluster/`) |

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~12000 |
| Agent tool calls | ~20 |
| Agent wall time | ~25 min |
| Files created/modified | 18 |
| Lines added/removed | +800 / -5 |
| Tests added | 8 |

---

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` — the transport row gained `GrpcTransport` (byte-level SPI over the service `ByteTransport`) + `InMemoryGrpcTransport`; `GrpcTimeout` described as value + unit (n/u/m/S/M/H).
- `README.md` — the timeout line corrected to the real `GrpcTimeout` grammar: value + unit suffix (n, u, m, S, M, H), e.g. `300n`, `30M`, `2H` (the old "nS/nM/nH" forms are unparseable by the pattern).

## 2026-12-25: Docs audit — README Documentation section

- `README.md` — added the missing footer + Documentation section linking `doc/ARCHITECTURE.md`, `doc/REQUIREMENTS.md`, `doc/COMPLIANCE.md` (rule: every README links its own doc trio).

## 2026-12-29: Service branch — real h2c TCP transport (`GrpcClientService` / `GrpcServerService`) + grpcio reference interop in BOTH roles; 389 tests

### Scope

The module had no real socket transport: the in-memory branch (loopback `GrpcChannel` → `GrpcServer.processRequest`) covered all message-level logic, and the authority-based `GrpcChannel` was a frame-level in-memory SIMULATION (paired `Http2Connection`s, answers `UNAVAILABLE` without a paired server) — yet the docs read as if production socket I/O were merely pending. Task #32 (the "implement missing actual interop tests — at least for gRPC" user directive): build the real socket branch, then a reference interop, then the docs.

### Changes

- `client/GrpcClientService.java` (new) — `AbstractService<GrpcCallResult, GrpcCallRequest>`; the D-14 "both branches, one core" split: a persistent multiplexed h2c connection on the manager-driven datapath (non-blocking `SocketChannel` → `TcpDataChannel` → `PipelineHttp2Transport`; the 24-byte client preface + first SETTINGS as the first bytes). Each `send(GrpcCallRequest)` rides a fresh stream: the shared `ClientCall` builds the request headers, the gRPC-framed request messages go out as DATA split at the max frame size (the last carrying END_STREAM), and a read loop consumes frames until END_STREAM on the call's stream (DATA, the trailer HEADERS, or a headers-only stream = trailers-only error). The response headers and the trailers share the stream's single header block (the HTTP/2 layer appends each HEADERS frame to it), so the result metadata is the merged custom view and the status reads through `GrpcHeaders.extractStatus/extractMessage`. D-38 30 s connect / D-39 90 s read budgets.
- `server/GrpcServerService.java` + `server/GrpcServerChannelHandler.java` (new) — mirrors the HTTP/2 service branch: per-connection vthread frame loop (preface buffer → streaming `Http2FrameCodec` → `Http2Connection.processFrame`), dispatch when the stream reaches HALF_CLOSED_REMOTE (headers + full body received), the call served by the shared `GrpcServer.processRequest`, response written in the gRPC shape — HEADERS (200, `application/grpc`, response metadata) + the gRPC-framed response messages as DATA (the stream is ended by the trailer frame, never by the data) + a trailer HEADERS with `grpc-status`/`grpc-message`, or a trailers-only HEADERS on error; a non-gRPC stream (missing `:path` or non-`application/grpc` content-type) is rejected trailers-only INTERNAL.
- `common/GrpcCallRequest.java` + `common/GrpcCallResult.java` (new) — the wire-independent call shape the socket branch exchanges (method + request messages + metadata → status + response messages + merged custom metadata view).
- `src/test/java/.../GrpcServiceBranchE2ETest.java` (new) — 9 tests, self-started server + client over loopback TCP on the manager-driven datapath: all four call types, the trailers-only error, the metadata round trip, UNIMPLEMENTED, the persistent multiplexed connection, the fail-fast refused connect.
- Docs: `AGENTS.md` (Key Interfaces / Package Breakdown / Key Patterns / Testing Practices — the simulation disclaimer), `README.md` (badge 380 → 389; the Service-branch usage section; the FALSE "real TCP I/O is pending" Known Limitation replaced with the accurate simulation statement + the sequential-calls limitation), `doc/ARCHITECTURE.md` (the L0 service-branch layer + shared-core paragraph, the Client Architecture service-branch path, the Integration table rows `web/http2` + `service`), `doc/COMPLIANCE.md` (the real-socket-transport + all-call-types-over-socket rows, the remote-channel row corrected — it does NOT throw `UnsupportedOperationException`, it simulates and answers `UNAVAILABLE`; flow control now ✅ inherited via web/http2's `Http2FlowControl` — that line had been ❌ since before the socket path existed; the Test Coverage Summary count 295 → 389).

### Verification

- Module: 389 tests / 0 failures (fresh surefire reconciliation; `./gradlew :lego-flow-grpc:test` green).
- Interop: grpcio 1.62.1 (Python reference) in BOTH roles — forward cell (lego client → grpcio server) 7/7: all four call types + INVALID_ARGUMENT trailers-only + the metadata echo + UNIMPLEMENTED; reverse cell (grpcio client → lego server) 6/6 via the one-shot container client, cross-checked against the lego server's independent record of exactly 6 calls with exact request fields. Details + the python `with_call` tuple bug found live: `interop-tests/doc/plans/WIP.md` §8.39.

## 2026-12-30: doc/specs pin — reference spec pinned locally (task #48)

doc/specs: gRPC PROTOCOL-HTTP2.md (the gRPC-over-HTTP2 specification, sha-pinned) local copy. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
