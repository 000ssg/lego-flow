# HTTP/3 Module — Architecture

## Module Purpose

The http3 module provides a complete HTTP/3 implementation (RFC 9114) for the Lego Flow framework, built on QUIC transport (RFC 9000) with QPACK header compression (RFC 9204). It extends the http module's feature system via `HttpFeatureCategory.HTTP3`. Its central goal is transparent HTTP/3 support: existing `HttpRouter` handlers and `HttpResponse` builders require no modification.

## Why a Separate Module

HTTP/3 is architecturally distinct from HTTP/1.1 and HTTP/2 because it runs over QUIC (UDP) rather than TCP:

| Concern | HTTP/1.1 + HTTP/2 (TCP) | HTTP/3 (QUIC/UDP) |
|---|---|---|
| Transport | TCP byte stream | UDP datagrams |
| Connection setup | TCP + TLS handshake (2-3 RTT) | Integrated TLS 1.3 (1 RTT, 0-RTT on resumption) |
| Multiplexing | Application-layer (HTTP/2 streams share TCP) | Transport-layer (QUIC streams are independent) |
| Head-of-line blocking | TCP packet loss blocks all streams | Only the affected stream is blocked |
| Loss recovery | TCP (kernel) | QUIC (application-layer, per packet number space) |
| Congestion control | TCP (kernel) | QUIC (application-layer, pluggable algorithm) |
| Connection identity | IP:port tuple | Connection IDs (survives network changes) |
| Header compression | HPACK (in-band, head-of-line blocking) | QPACK (out-of-band encoder/decoder streams) |

These differences mean that QUIC requires its own connection lifecycle, packet codec, loss recovery, congestion control, and migration logic — none of which exist in the TCP-based http or http2 modules. A separate module keeps these concerns cleanly isolated.

The same separation pattern was used for http2 (separate from http) for similar reasons: HTTP/2's binary framing layer is fundamentally different from HTTP/1.1's text-based protocol, warranting its own module.

## Layer Overview

```mermaid
graph TD
    L1["Http3Server / Http3Client<br/>(entry points, connection accept)"]
    L2["Http3Connection<br/>(stream dispatch, settings, GOAWAY)"]
    L3a["QuicStreamManager<br/>(stream lifecycle, request/push/ctrl)"]
    L3b["Http3Feature / Http3UpgradeHandler<br/>(HttpFeatureCategory.HTTP3, Alt-Svc)"]
    L4["Http3RequestAdapter<br/>(pseudo-header → HttpRequest → HttpRouter → response)"]
    L5["QpackEncoder / QpackDecoder<br/>(static table 99 entries, dynamic table,<br/>encoder/decoder streams)"]
    L6["HTTP/3 Framing<br/>(DATA, HEADERS, CANCEL_PUSH, SETTINGS,<br/>PUSH_PROMISE, GOAWAY, MAX_PUSH_ID)"]

    subgraph QUIC["QUIC Transport Layer"]
        Q1["QuicPacket / QuicPacketCodec<br/>(long/short headers, pkt numbers)"]
        Q2["QuicStream<br/>(bidir, unidir)"]
        Q3["QuicConnection<br/>(handshake, close, migrate)"]
        Q4["QuicTlsHandshake<br/>(self-contained TLS 1.3)"]
        Q5["QuicLossDetection<br/>(ACK, PTO, RTT)"]
        Q6["QuicCongestionController<br/>(Reno, slow start, recovery)"]
    end

    L8["transport adapters<br/>(Http3Transport, InMemoryHttp3Transport)"]

    L1 --> L2
    L2 --> L3a
    L2 --> L3b
    L3a --> L4
    L3b --> L4
    L4 --> L5
    L5 --> L6
    L6 --> QUIC
    QUIC --> L8
```

## Key Abstractions

### QUIC Transport Layer (RFC 9000)

#### QuicPacket / QuicPacketCodec

QUIC defines multiple packet types for different handshake phases:
- **Initial** — first packet, carries TLS ClientHello, uses Initial keys
- **Handshake** — carries TLS handshake messages, uses Handshake keys
- **0-RTT** — early data on resumption, uses 0-RTT keys
- **1-RTT** — application data after handshake, uses Application keys (short header)
- **Retry** — server-issued token for address validation

`QuicPacketCodec` encodes/decodes long and short header packets, variable-length connection IDs, and packet numbers. Per-packet cryptographic protection is implemented in the `Quic*` crypto classes below (golden-vector-pinned) and applied by the live `QuicUdpEndpoint` (below).

#### QUIC Packet Protection (RFC 9001 / RFC 8439)

The packet-protection stack, each layer pinned by the spec's printed golden vectors:
- **`QuicKeySchedule`** — HKDF-Extract/Expand + HKDF-Expand-Label in the RFC 9001 A.1 printed info form (`uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖ uint8(context-len)` — NOT the classic RFC 8446 layout); initial salt → initial secret → client/server initial key/iv/hp; `deriveAeadKeys` for 1-RTT-style secrets; `keyUpdate` ("quic ku"); retry constants derived from the fixed retry secret (§5.8)
- **`QuicAead`** — AEAD_AES_128_GCM (JDK Cipher) and AEAD_CHACHA20_POLY1305 (self-contained over `QuicChaCha20` + `QuicPoly1305`; counter-1 payload stream, one-time key at counter 0, the §2.8.1 MAC buffer)
- **`QuicPoly1305`** — little-endian BigInteger mod-p tag (p = 2^130 − 5, clamped r, 0x01 partial-block terminator)
- **`QuicHeaderProtection`** — the 5-byte mask (AES-ECB block / ChaCha20 keystream with counter = sample[0..4) LE, nonce = sample[4..16)), the IV-XOR-pn nonce, and the byte-0 (long 4-bit / short 5-bit) + PN-byte masking
- **`QuicPacketProtection`** — the protect/unprotect composition: nonce from the FULL packet number (the header carries only the truncated form), AAD = the unprotected header (recovered by the involution mask XOR on unprotect), sample at packet offset `pn_offset + 4`; plus `retryIntegrity` (empty-plaintext GCM over ODCID ‖ Retry-minus-tag)

#### QuicUdpEndpoint

The live UDP endpoint of a single QUIC connection — the branch-agnostic
composition of every golden-pinned primitive into the live send/receive
path:

- **The sink seam** — the endpoint owns no channel. Outbound packets
  leave through `transport/QuicDatagramSink` (`send(ByteBuffer,
  SocketAddress)` — the `CoapDatagramSink` shape, iot/coaw WIP D-30);
  inbound datagrams are fed through `onDatagram(ByteBuffer,
  SocketAddress)`. The loopback/test branch passes a sink over its own
  `DatagramChannel`; the service branch (C5) passes the
  channel-manager-driven `UdpDataChannel::sendTo`. One protocol core,
  no fork per branch.
- **The protected send path** — assemble → protect (full pn for the
  nonce, truncated pn in the header, AAD = the unprotected header
  including the pn) → sink. Small frames are padded with PADDING
  frames up to the RFC 9001 §5.5 minimum sample length (the 16-byte
  sample at pn_offset + 4 must fit — payload + 16 ≥ 20 − pnLen).
- **The receive path** — the Protected pnLen is recovered by the
  bounded 4→1 candidate search (rfc9000 §17.2: the pnLen bits are
  protected in both header forms): each candidate unmasks byte 0
  (self-consistency: the unmasked low two bits read back the
  candidate with zero reserved bits) and the AEAD tag is the final
  verifier — a wrong candidate discards, it never closes the
  connection. The full packet number is reconstructed per RFC 9001
  §5.3 (largest-received window; out-of-window discards).
- **The TLS flight wiring** — the CRYPTO stream is one stream per
  endpoint: the server pulls `serverHelloFlight()` (Initial keys) +
  `serverPostFlight()` (Handshake keys) after the first `accept()`
  and sends the post flight at CRYPTO offset len(ServerHello); the
  client's Finished continues its ClientHello; the server's
  NewSessionTicket continues after the post flight. The endpoint
  tracks its own stream end (`myCryptoOffset`).
- **RFC 9002 live** — ACKs credit the congestion window (10×1200 B
  initial) and drain queued 1-RTT stream data; lost packets
  retransmit with their frames; a recovery virtual thread parks on
  the PTO deadline and fires the probe in the oldest space
  (exponential backoff). The clock is an injected `LongSupplier` —
  `tick(nowNs)` is the deterministic pin-test seam (no sleep
  stimuli).
- **Close semantics** — local failure sends CONNECTION_CLOSE at the
  highest key level (CRYPTO_ERROR = 0x0100 + alert, RFC 9001 §4.8);
  a peer close stops silently (no response).

```mermaid
graph LR
    A[Datagram sink<br/>loopback / service branch] -->|QuicDatagramSink.send| B[QuicUdpEndpoint]
    C[onDatagram] --> B
    B -->|encodePacketMeta| D[QuicPacketCodec<br/>EncodedPacket meta]
    B -->|protect: full pn nonce, AAD incl. pn| E[QuicPacketProtection<br/>+ QuicHeaderProtection]
    B -->|cryptographic feed| F[QuicTlsHandshake<br/>self-contained TLS 1.3]
    B -->|ACK credit / loss / PTO| G[QuicLossDetection +<br/>QuicCongestionController]
    G -->|retransmit / probe| B
    B -->|stream data, fin| H[stream listener]
```

#### The Service Branch (C5)

The channel-manager-driven socket I/O (the CoAP service-branch
precedent, D-30) runs the live endpoint through the service layer:

- **`Http3ServerService`** — one bound non-blocking `DatagramChannel`
  (wildcard, the configured port) wrapped in `UdpDataChannel`,
  registered with the `SelectableChannelManager`; the service branch
  has NO self-owned acceptor — a new QUIC connection IS its first
  Initial packet. `Http3ServerChannelHandler` demultiplexes each
  inbound datagram by destination CID: long headers are
  self-describing (RFC 9000 §17.2: the DCID length is byte 5, the
  DCID starts at byte 6 — the offset the first wiring got wrong,
  which derived Initial keys from an empty ODCID and AEAD-failed
  every client Initial), short headers carry the server's fixed
  8-byte source CID. A client's Initial starts a connection (the
  `byOdcid` map, first contact) plus the server's own SCID in
  `byScid` for all later packets; unknown CIDs are dropped
  (stateless reset out of scope). Each connection is a
  `QuicUdpEndpoint.server(…, UdpDataChannel::sendTo, …)` + a
  `Http3UdpConnection` with the request callback bound to the
  service's `HttpRequestHandler`.
- **`Http3ClientService`** — one QUIC connection per service (the
  CoAP client shape): family-matched wildcard channel on an ephemeral
  port (D-13b: a dual-stack wildcard loses single-stack loopback
  datagrams on JDK 25 / Darwin), `QuicUdpEndpoint.client(…,
  udp::sendTo, trust, ["h3"])` + `Http3UdpConnection`,
  `send(HttpRequest) → CompletableFuture<HttpResponse>` (fails loudly
  before the handshake completes).
- **`Http3UdpConnection`** — the branch-agnostic live RFC 9114
  session both services run: stream-ID allocation per RFC 9000 §2.1
  (client bidi 4k+0 / server 4k+1, client uni 4k+2 / server 4k+3),
  `initialize()` opening the control (type ‖ SETTINGS, left open) +
  QPACK encoder/decoder streams, QPACK header blocks with the
  instruction-flush-before-referencing order + Section
  Acknowledgments, bidirectional streams parsed on FIN,
  unidirectional streams parsed incrementally, the request dispatch
  callback, and `close()` (CONNECTION_CLOSE + pending-future
  failure).
- **Teardown invariant** — `SelectableChannelManager.unregisterChannel`
  closes the channel, so both services close their connections FIRST
  (the CONNECTION_CLOSE must leave through the still-open channel),
  then unregister, then close.

```mermaid
graph LR
    M[SelectableChannelManager] -->|selector| U[UdpDataChannel<br/>bound non-blocking UDP]
    U -->|onDatagram| H[Http3ServerChannelHandler<br/>demux by DCID]
    H -->|byOdcid / byScid| E1[QuicUdpEndpoint ×N<br/>one per connection]
    H -->|sendTo sink| U
    E1 --> S[Http3UdpConnection<br/>RFC 9114 + QPACK]
    S --> R[HttpRequestHandler]
```

#### QuicConnection

Owns the lifecycle of a single QUIC connection:
- TLS 1.3 handshake — the self-contained `QuicTlsHandshake` (QUIC profile; `QuicTlsEngine` is the superseded prototype path) — with `HandshakePhase` tracking (INITIAL, HANDSHAKE, ESTABLISHED, CLOSED)
- ALPN negotiation ("h3"), cipher suite, and protocol version storage
- Stream creation and management via `QuicStreamManager`
- Packet send/receive via `sendFrame`/`receivePacket`, driven by the transport adapters
- Address migration via `migrate(SocketAddress)`
- Connection close with error codes (transitions to CLOSED phase)

The `HandshakePhase` enum maps directly to QUIC encryption levels:
- **INITIAL** — connection created, no handshake started
- **HANDSHAKE** — TLS handshake in progress (SSLEngine driving NEED_WRAP/NEED_UNWRAP/NEED_TASK)
- **ESTABLISHED** — handshake complete, ALPN/cipher/protocol negotiated, application data flows
- **CLOSED** — connection closed, TLS engine shut down

In simulated mode (no real UDP peer), the handshake completes via `completeSimulatedHandshake()` which sets default negotiated values (ALPN="h3", cipher="TLS_AES_128_GCM_SHA256", protocol="TLSv1.3").

#### QuicStream

Individual QUIC stream (bidirectional or unidirectional). Provides ordered, reliable byte delivery within the stream. Streams are independent at the transport level — loss on one stream does not block others.

#### QuicTlsHandshake

The self-contained TLS 1.3 handshake of the QUIC profile (RFC 9001 §8, no PSK in the initial flight): a five-flight client/server state machine (ClientHello → ServerHello → EE‖Certificate‖CertificateVerify‖Finished → Finished → NewSessionTicket) over the CRYPTO byte stream. The `QuicTls13*` classes are its primitives: `QuicTls13Messages` (the RFC 8446 §6/§7.4 wire codec), `QuicTls13Cipher` (the three QUIC-permitted suites), `QuicTls13Ecdhe` (the self-contained RFC 7748 §5 x25519 ladder — public key = `X25519(k, u=9)`, no base-point encoding), `QuicTls13Transcript` (the RFC 8446 §4.4.1 running hash), `QuicTls13Signature` (CertificateVerify: ECDSA + RSA-PSS), `QuicTls13Trust` (pinned/system validation), `QuicTls13CryptoStream` (RFC 9000 §12 CRYPTO reassembly), and the cipher-suite-hash-parameterized key schedule in `QuicKeySchedule` (RFC 8446 §7.1, incl. the two-step master secret). It exports per-phase send/receive keying material for the packet protection, driven live by `QuicUdpEndpoint` (the CRYPTO flight wiring above). The SSLEngine-based `QuicTlsEngine` remains as the superseded prototype path (record-level TLS; retained with its tests).

#### QuicLossDetection

Tracks sent packets per packet number space (Initial, Handshake, Application). Loss detection uses:
- ACK ranges — packets not acknowledged within a threshold are declared lost
- Time threshold (9/8 of smoothed RTT)
- Probe Timeout (PTO) — if no ACK received within estimated RTT + margin, send probe packets
- Built-in RTT estimation (smoothed RTT, RTT variance, minimum RTT, latest RTT)

#### QuicCongestionController

Reno-like congestion control:
- **Slow start** — exponential window growth until first loss
- **Congestion avoidance** — linear window growth after loss
- **Recovery** — window halved on loss, fast recovery on ACK
- Persistent congestion detection and a minimum window floor

#### Connection Migration

`QuicConnection.migrate(newAddress)` moves the connection to a new network path (e.g., WiFi to cellular). PATH_CHALLENGE / PATH_RESPONSE QUIC frames validate new paths. Connection IDs ensure the connection identity survives address changes.

### QPACK Header Compression (RFC 9204)

#### QpackEncoder / QpackDecoder

QPACK avoids HPACK's head-of-line blocking by separating dynamic table updates from header blocks:
- **Encoder stream** (unidirectional, encoder → decoder) — carries table insert, duplicate, and set-capacity instructions
- **Decoder stream** (unidirectional, decoder → encoder) — carries insert count increment and header acknowledgment
- **Header blocks** on request streams reference the dynamic table by index; the decoder blocks only if a referenced entry has not yet arrived on the encoder stream

#### QpackStaticTable

99 entries (larger than HPACK's 61), covering common HTTP/3 pseudo-headers and header fields per RFC 9204 Appendix A.

#### QpackDynamicTable

Per-connection table with insertion via encoder stream. Entries are indexed by absolute insertion count. The table supports configurable maximum capacity (controlled by SETTINGS_QPACK_MAX_TABLE_CAPACITY).

**Indexing modes:**
- **Relative index** — 0 = newest entry, increases toward older entries (used in header blocks)
- **Absolute index** — monotonically increasing since table creation, equals `insertCount + droppedCount` (used for Required Insert Count)
- **Post-base index** — references entries added after the base, used for entries inserted during the current header block

**Encoder instructions** (sent on encoder stream, processed by decoder):
- `Insert With Static Name Reference` — copy name from static table, provide value
- `Insert With Dynamic Name Reference` — copy name from dynamic table, provide value
- `Insert With Literal Name` — both name and value as literals
- `Set Dynamic Table Capacity` — resize the table
- `Duplicate` — duplicate an existing dynamic entry

**Decoder instructions** (sent on decoder stream, processed by encoder):
- `Section Acknowledgment` — acknowledge processing of a header block for a stream
- `Stream Cancellation` — cancel all references for a stream
- `Insert Count Increment` — increment Known Received Count

**Required Insert Count and Known Received Count** enable the decoder to determine whether all referenced dynamic table entries have been received before attempting to decode a header block.

### HTTP/3 Framing (RFC 9114)

#### Http3Frame / Http3FrameCodec

HTTP/3 frames are simpler than HTTP/2 frames (no flags byte, variable-length type and length fields):
- **DATA** — request/response body
- **HEADERS** — QPACK-encoded header block
- **CANCEL_PUSH** — cancel a server push
- **SETTINGS** — connection-level settings (different parameters than HTTP/2)
- **PUSH_PROMISE** — server push (on request stream, not a separate frame type like HTTP/2)
- **GOAWAY** — graceful shutdown with last stream ID
- **MAX_PUSH_ID** — maximum push ID the client will accept

### Feature Integration

#### Http3Feature

Implements `HttpFeature` with category `HttpFeatureCategory.HTTP3` and registers itself with the feature registry. `Http3UpgradeHandler` generates and parses `Alt-Svc` header values so HTTP/1.1 and HTTP/2 responses can advertise HTTP/3 availability.

#### Http3RequestAdapter

Same bridge pattern as http2:
1. Extracts pseudo-headers (`:method`, `:path`, `:authority`, `:scheme`)
2. Constructs a standard `HttpRequest`
3. Calls `HttpRouter.dispatch(ctx, request)`
4. Encodes the `HttpResponse` as HEADERS + DATA frames on the QUIC stream

## Data Flow — HTTP/3 Request Lifecycle

### Server-Side

```mermaid
graph TD
    UDP1["transport bytes (Http3Transport)"] --> Decode["QuicPacketCodec.decode → QuicPacket"]
    Decode --> Process["QuicConnection.receivePacket(packet)"]
    Process --> Stream["Extract QUIC STREAM frames → deliver to QuicStream"]
    Stream --> H3Decode["Http3FrameCodec.decode(streamBytes) → Http3Frame"]
    H3Decode --> QPACK["HEADERS: QpackDecoder.decode(headerBlock) → header list"]
    QPACK --> Dispatch["Http3Server.handleRequest(connection, stream, headers, body)"]
    Dispatch --> Req["Http3RequestAdapter.adaptRequest → HttpRequest (from pseudo-headers)"]
    Req --> Router["HttpRouter.dispatch(ctx, request) → HttpResponse"]
    Router --> EncH["HEADERS frame with :status pseudo-header"]
    EncH --> EncD["DATA frames (body)"]
    EncD --> Write["Write to QuicStream"]
    Write --> Send["transport send"]
```

### 0-RTT Flow

```mermaid
graph TD
    A["Client with 0-RTT enabled (Http3Config.enable0Rtt)"] --> B["QuicConnection.connect(address)"]
    B --> C["Send Initial packet with TLS ClientHello<br/>+ early data indication"]
    C --> D["Send 0-RTT packet with application data<br/>(HTTP/3 request)"]
    D --> E["Server validates session ticket,<br/>accepts early data"]
    E --> F["Server sends Handshake + 1-RTT response"]
    F --> G["Connection upgraded to 1-RTT keys"]
    G --> H["Normal HTTP/3 processing continues"]
```

### Connection Migration Flow

```mermaid
graph TD
    A["Peer address changes (e.g., WiFi → cellular)"] --> B["New source IP:port observed"]
    B --> C["PATH_CHALLENGE frame sent on the new path"]
    C --> D["Peer responds with PATH_RESPONSE"]
    D --> E["QuicConnection.migrate(newAddress)"]
    E --> F["Connection continues on new path<br/>with same connection ID"]
    F --> G["Congestion state tracked per path"]
```

## Comparison with HTTP/2 Module

| Aspect | http2 | http3 |
|---|---|---|
| Transport | TCP (via NIO SelectableChannel) | QUIC over UDP (via transport adapters) |
| Header compression | HPACK (RFC 7541, 61 static entries) | QPACK (RFC 9204, 99 static entries) |
| Multiplexing | HTTP/2 streams over single TCP | QUIC streams (transport-level independence) |
| Head-of-line blocking | TCP loss blocks all streams | Only affected QUIC stream blocked |
| Connection setup | TCP + TLS (2+ RTT) | Integrated TLS 1.3 (1 RTT, 0-RTT on resume) |
| Connection identity | TCP 4-tuple | QUIC connection IDs |
| Migration | Not supported | Connection ID-based migration |
| Feature category | HttpFeatureCategory.HTTP2 | HttpFeatureCategory.HTTP3 |
| Bridge pattern | Http2RequestAdapter → HttpRouter | Http3RequestAdapter → HttpRouter |

## Thread Safety Model

- **Packet processing**: `QuicConnection.receivePacket` is driven by the transport thread; decode and route to streams happens on that thread
- **QPACK dynamic table**: per-connection, accessed from the processing thread
- **Congestion control**: `QuicCongestionController` window values are updated as ACKs are processed
- **Connection migration**: `migrate` is serialized through the connection; the new address takes effect before subsequent packets are sent

## Extension Points

- **Settings customization**: `Http3Config` fluent setters override any default (max concurrent streams, QPACK table capacity, blocked streams, idle timeout, initial max data, push, 0-RTT, port, host)
- **Push**: enable via `Http3Config.enablePush(true)`; PUSH_PROMISE frames are produced by `Http3Server.handlePushPromise`
- **Frame listeners**: `QuicConnection.addFrameListener(Consumer<QuicFrame>)` observes every processed frame
- **Feature composition**: add `new Http3Feature()` to any `HttpFeatureSet` (or use `Http3Profiles`) to enable HTTP/3 on an existing HTTP/1.1 or HTTP/2 server; use `Http3UpgradeHandler` to generate the `Alt-Svc` advertisement

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../../../doc/ARCHITECTURE.md) | [Root README](../../../README.md)
