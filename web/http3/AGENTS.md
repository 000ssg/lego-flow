# web / http3 — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **http3** module is a full HTTP/3 implementation compliant with RFC 9114, built on QUIC transport (RFC 9000) with QPACK header compression (RFC 9204). It covers QUIC connection management, packet encoding/decoding, loss recovery, congestion control, 0-RTT, connection migration, QPACK header compression, HTTP/3 framing, server push, and Alt-Svc discovery. The module plugs into the existing `http` module's feature system via `Http3Feature` and bridges to `HttpRouter` so existing request handlers require no changes.

## Key Interfaces

### QuicConnection
QUIC connection lifecycle: handshake (self-contained TLS 1.3 of the QUIC profile — `QuicTlsHandshake` drives the five CRYPTO-frame flights, `QuicTls13*` provide the RFC 8446 message codec / key schedule / transcript / self-contained x25519; the SSLEngine-based `QuicTlsEngine` is the superseded prototype path), stream creation, packet send/receive, address migration, connection close. Stores negotiated ALPN ("h3"), cipher suite, and protocol version.

### QuicStream
Bidirectional or unidirectional QUIC stream. Supports ordered byte delivery within a stream while allowing independent progress across streams (no head-of-line blocking).

### QuicPacket / QuicPacketCodec
QUIC packet types (Initial, Handshake, 0-RTT, 1-RTT, Retry). Codec handles long/short header encoding, connection ID parsing, and packet number decoding. The codec builds to the final RFC 9000 (version 0x00000001) pinned in `doc/specs/` (Long Packet Type in mask 0x30, PN length in byte 0's low 2 bits, Initial Token field, Retry without PN/Length; the spec-version verification record — no drift between the live path, the pinned text, and the aioquic reference — is in `doc/specs/README.md`).

### Quic crypto (RFC 9001 / RFC 8439)
Per-packet protection primitives, every layer pinned by the spec's printed golden vectors (Protocol Fix Discipline — the A.1/A.2/A.3/A.4/A.5 values, not round-trips): `QuicKeySchedule` (HKDF + Expand-Label in the A.1 printed info form — NOT classic RFC 8446; initial keys, "quic key/iv/hp/ku", retry constants), `QuicAead` (AES-128-GCM via JDK + self-contained ChaCha20-Poly1305), `QuicPoly1305` (LE, BigInteger mod p), `QuicHeaderProtection` (masks, IV-XOR-pn nonce, byte-0/PN masking), `QuicPacketProtection` (protect/unprotect glue — full pn for the nonce, truncated pn in the header, AAD = unprotected header, sample at pn_offset+4; `retryIntegrity`). The live `QuicUdpEndpoint` path applies these to every sent/received packet (C4+).

### QuicLossDetection / QuicCongestionController
Loss detection via ACK ranges, time thresholds, RTT estimation, and probe timeout (PTO) with exponential backoff. Congestion control using a Reno-like algorithm with slow start, congestion avoidance, and recovery phases.

### Connection Migration
`QuicConnection.migrate(newAddress)` moves the connection to a new network path. PATH_CHALLENGE / PATH_RESPONSE frames (QUIC frame types) validate new paths.

### QpackEncoder / QpackDecoder
QPACK header compression (RFC 9204). Uses a 99-entry static table (larger than HPACK's 61), per-connection dynamic table, and dedicated encoder/decoder streams to avoid head-of-line blocking during header compression. Encoder supports dynamic table insertion via `setUseDynamicTable(true)`, generates encoder instructions (Insert With Name Reference, Insert With Literal Name, Set Capacity, Duplicate), and writes proper Required Insert Count / Delta Base prefix. Decoder processes encoder instructions and generates decoder instructions (Section Acknowledgment, Stream Cancellation, Insert Count Increment).

### Http3Frame / Http3FrameCodec
HTTP/3 frame representation and codec for frame types: DATA, HEADERS, CANCEL_PUSH, SETTINGS, PUSH_PROMISE, GOAWAY, MAX_PUSH_ID.

### QuicStreamManager / QuicFlowControl
`QuicStreamManager` owns streams for a connection and enforces MAX_STREAMS concurrency. `QuicFlowControl` tracks connection-level and stream-level data windows.

### Http3Connection
Central coordinator for a single HTTP/3 connection: manages QUIC connection, HTTP/3 control streams, settings negotiation, GOAWAY, and request dispatch.

### Http3Server / Http3Client
Standalone HTTP/3 server and client. `Http3Server` accepts `QuicConnection`s (`acceptConnection`) and dispatches requests to the `HttpRouter`; `start()`/`stop()` manage the server lifecycle (`stop()` closes all active connections); byte I/O arrives via the `transport/` adapters. `Http3Client` supports multiplexed requests with optional 0-RTT. `Http3Client.send(request)` QPACK-encodes request headers into HEADERS frames, sends DATA frames for the body, decodes response HEADERS+DATA frames, and returns `HttpResponse`; `sendAsync` returns `CompletableFuture<HttpResponse>`. Exposes `negotiatedAlpn()`, `negotiatedCipherSuite()`, and `handshakePhase()` from the underlying QUIC connection.

### Http3RequestAdapter
Converts HTTP/3 headers + data into an `HttpRequest` and routes through `HttpRouter`, then serializes the `HttpResponse` back as HEADERS + DATA frames on a QUIC stream.

### Http3Feature / Http3UpgradeHandler
`Http3Feature` implements `HttpFeature` with category `HttpFeatureCategory.HTTP3`. `Http3UpgradeHandler` generates/parses `Alt-Svc` header values (RFC 7838) to advertise HTTP/3 availability to HTTP/1.1 and HTTP/2 clients.

## Package Structure

```
ssg.legoflow.http3/
  (root)             — Http3Connection, Http3UdpConnection (the branch-agnostic live RFC 9114 session), Http3Frame, Http3FrameCodec, Http3FrameType, Http3Settings, Http3ErrorCode
  quic/              — QuicConnection, QuicStream, QuicStreamManager, QuicStreamState, QuicPacket, QuicPacketCodec, QuicPacketType, QuicFrame, QuicFrameType, QuicSettings, QuicErrorCode, QuicFlowControl, QuicTlsEngine, QuicTlsHandshake, QuicTls13Messages, QuicTls13Cipher, QuicTls13Ecdhe, QuicTls13Transcript, QuicTls13Signature, QuicTls13Trust, QuicTls13CryptoStream, QuicTransportParameters, QuicTlsException, QuicLossDetection, QuicCongestionController, QuicConnectionState, QuicChaCha20, QuicPoly1305, QuicAead, QuicKeySchedule, QuicHeaderProtection, QuicPacketProtection, QuicUdpEndpoint
  qpack/             — QpackEncoder, QpackDecoder, QpackStaticTable, QpackDynamicTable, QpackHuffman
  server/            — Http3Server, Http3ServerHandler, Http3RequestAdapter
  server/service/    — Http3ServerService, Http3ServerChannelHandler (service branch: demux by DCID)
  client/            — Http3Client
  client/service/    — Http3ClientService, Http3ClientChannelHandler (service branch: one connection per service)
  feature/           — Http3Feature, Http3UpgradeHandler (Alt-Svc)
  config/            — Http3Config, Http3Profiles
  transport/         — Http3Transport, InMemoryHttp3Transport, QuicDatagramSink
```

Demo applications (SimpleHttp3Server, MultiplexingDemo, ZeroRttDemo, ConnectionMigrationDemo, ServerPushDemo, `DemoHttp3All`) live in the top-level `demos` module (`ssg.legoflow.http3.demo`), not in this module.

## Key Design Decisions

- **QUIC transport is self-contained** — the `quic/` package handles all transport-level concerns (packets, streams, TLS engine, loss detection, congestion control) independently of HTTP/3 framing
- **QPACK encoder/decoder streams** — dedicated unidirectional QUIC streams carry dynamic table updates, avoiding head-of-line blocking that HPACK suffers in HTTP/2
- **Transport-agnostic core** — protocol logic consumes/produces frames and packets; byte I/O is provided by the `transport/` adapters (in-memory for tests)
- **Separate module from http** — QUIC uses UDP (fundamentally different from TCP byte streams), requiring its own connection lifecycle, loss detection, and congestion control; this justifies a separate module rather than extending http inline
- **HttpRouter bridge** — same pattern as http2: `Http3RequestAdapter` reconstructs `HttpRequest` from pseudo-headers, routes through the unchanged `HttpRouter`, and serializes the response
- **0-RTT** — enabled via `Http3Config.enable0Rtt(true)` / `Http3Client.setZeroRttEnabled`; early data is sent with the first packet flight
- **Transport parameters are sent in BOTH roles, complete** — `QuicTransportParameters.encode` must write every limit a peer needs to talk to us in client AND server mode: an ABSENT `initial_max_streams_uni` (RFC 9000 §18.2) means the peer cannot open ANY uni stream — and the peer's HTTP/3 control stream is one, which go-quic opens before it accepts request streams, so the omission is a silent deadlock, not an error (C6b; details in `doc/COMPLIANCE.md` §18 row + `doc/REQUIREMENTS.md`)

## Dependencies

- **blocks** — DP/DF data processing framework
- **service** — service lifecycle, scoped contexts, `DataChannel` for the transport adapters
- **http** — `HttpFeature`, `HttpFeatureCategory`, `HttpRouter`, `HttpRequest`, `HttpResponse`

## Testing

- **Framework**: JUnit 5 + AssertJ
- QUIC tests: packet encode/decode, stream state machine, loss detection, congestion control, flow control, TLS engine
- QPACK tests: static table lookups, dynamic table operations, encoder/decoder instructions, Huffman, header block encode/decode
- HTTP/3 tests: frame codec round-trips, settings, connection
- Server tests: end-to-end request/response, server push
- Client tests: request send, response parsing, 0-RTT
- Demo tests live in the `demos` module (`ssg.legoflow.http3.demo`)
