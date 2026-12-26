# HTTP/3 Compliance Report

## Specifications Covered
- RFC 9114 — HTTP/3
- RFC 9000 — QUIC: A UDP-Based Multiplexed and Secure Transport
- RFC 9001 — Using TLS to Secure QUIC
- RFC 9002 — QUIC Loss Detection and Congestion Control
- RFC 9204 — QPACK: Field Compression for HTTP/3

## Compliance Matrix

### RFC 9114 — HTTP/3

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4 | HTTP/3 connection setup over QUIC | ✅ Implemented | `Http3Connection`; `Http3ConnectionTest` |
| §4.1 | Unidirectional streams (control, QPACK encoder/decoder) | ✅ Implemented | `Http3Connection` manages control/encoder/decoder streams; `Http3ConnectionTest` |
| §4.3 | Settings exchange (SETTINGS frame on control stream) | ✅ Implemented | `Http3Settings`; `Http3SettingsTest` |
| §4.4 | GOAWAY frame for graceful shutdown | ✅ Implemented | `Http3FrameType.GOAWAY`; `Http3ConnectionTest` |
| §6 | Stream mapping (request streams, push streams, control streams) | ✅ Implemented | `Http3Connection` and server/client handlers; `Http3ServerTest`, `Http3ClientTest` |
| §7.1 | Frame layout (type + length + payload, variable-length encoding) | ✅ Implemented | `Http3FrameCodec`; `Http3FrameCodecTest` |
| §7.2.1 | DATA frame | ✅ Implemented | `Http3FrameType.DATA`; `Http3FrameCodecTest` |
| §7.2.2 | HEADERS frame | ✅ Implemented | `Http3FrameType.HEADERS`; `Http3FrameCodecTest` |
| §7.2.3 | CANCEL_PUSH frame | ✅ Implemented | `Http3FrameType.CANCEL_PUSH`; `Http3FrameCodecTest` |
| §7.2.4 | SETTINGS frame | ✅ Implemented | `Http3FrameType.SETTINGS`; `Http3SettingsTest` |
| §7.2.5 | PUSH_PROMISE frame | ✅ Implemented | `Http3FrameType.PUSH_PROMISE`; `ServerPushDemoTest` |
| §7.2.6 | GOAWAY frame | ✅ Implemented | `Http3FrameType.GOAWAY`; `Http3ConnectionTest` |
| §7.2.7 | MAX_PUSH_ID frame | ✅ Implemented | `Http3FrameType.MAX_PUSH_ID`; `Http3FrameCodecTest` |
| §8 | Error handling (H3 error codes) | ✅ Implemented | `Http3ErrorCode`; `Http3ConnectionTest` |
| §8.1 | Request/response exchange over QUIC streams | ✅ Implemented | `Http3RequestAdapter`; `Http3RequestAdapterTest`, `Http3ServerTest` |
| §8.1.1 | Pseudo-header fields (:method, :scheme, :authority, :path, :status) | ✅ Implemented | `Http3RequestAdapter` handles pseudo-headers; `Http3RequestAdapterTest` |
| §8.4 | Server push | ✅ Implemented | `ServerPushDemoTest` |
| §9 | Alt-Svc for HTTP/3 discovery | ✅ Implemented | `Http3UpgradeHandler`; `Http3UpgradeHandlerTest` |

### RFC 9000 — QUIC Transport

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.1 | Stream types (bidirectional, unidirectional) | ✅ Implemented | `QuicStream` with types; `QuicStreamTest` |
| §2.2 | Stream send/receive operations | ✅ Implemented | `QuicStream`; `QuicStreamTest` |
| §3.1-3.3 | Stream states (send/receive state machines) | ✅ Implemented | `QuicStreamState` with 7 states (IDLE, OPEN, HALF_CLOSED_LOCAL/REMOTE, CLOSED, RESET_SENT, RESET_RECEIVED); `QuicStreamTest` |
| §4 | Flow control (connection-level and stream-level) | ✅ Implemented | `QuicFlowControl`; `QuicFlowControlTest` |
| §4.1 | Data flow control (MAX_DATA, MAX_STREAM_DATA) | ✅ Implemented | `QuicFrameType.MAX_DATA/MAX_STREAM_DATA`; `QuicFlowControlTest` |
| §4.6 | Stream concurrency control (MAX_STREAMS) | ✅ Implemented | `QuicStreamManager`; `QuicStreamManagerTest` |
| §5.1 | Connection establishment (handshake) | ✅ Implemented | `QuicConnection`; `QuicConnectionTest` |
| §5.2 | Connection ID management | ✅ Implemented | `QuicConnection`; `QuicConnectionTest` |
| §7 | Packet types (Initial, Handshake, 0-RTT, 1-RTT, Retry) | ✅ Implemented | `QuicPacketType` enum (5 types); `QuicPacketCodecTest` |
| §9 | Connection migration | ✅ Implemented | `ConnectionMigrationDemo`; `ConnectionMigrationDemoTest` |
| §9.1 | Path validation (PATH_CHALLENGE / PATH_RESPONSE) | ✅ Implemented | `QuicFrameType.PATH_CHALLENGE/PATH_RESPONSE`; `ConnectionMigrationDemoTest` |
| §10.1 | Connection close (CONNECTION_CLOSE frame) | ✅ Implemented | `QuicFrameType.CONNECTION_CLOSE`; `QuicConnectionTest` |
| §12.4 | Frame types (22 QUIC frame types) | ✅ Implemented | `QuicFrameType` registry (24 constants, all v1 codes incl. ACK 0x02/0x03 and CONNECTION_CLOSE 0x1c/0x1d); `QuicFrame` sealed hierarchy |
| §17 | Packet encoding/decoding | ✅ Implemented (wire format) | `QuicPacketCodec`: long/short headers, variable CIDs (0..20 B), Retry (tag-terminated token), Version Negotiation; spec-pinned golden vectors in `QuicPacketCodecTest` (live cross-implementation verification pending) |
| §17.2 | Long header packets | ✅ Implemented (wire format) | Initial, 0-RTT, Handshake, Retry, Version Negotiation in `QuicPacketType`; `QuicPacketCodecTest` |
| §17.3 | Short header packets (1-RTT) | ✅ Implemented (wire format) | `QuicPacketType.ONE_RTT`; peer CID length via `QuicPacketCodec.setShortHeaderCidLength`; `QuicPacketCodecTest` |
| §18 | Transport parameters | ✅ Implemented | `QuicSettings`; `QuicSettingsTest` |
| §19 | Frame types detailed | ✅ Implemented (wire format) | Per-frame §19 layouts encode/decoded in `QuicPacketCodec` (STREAM flags 0x08..0x0f, ACK ranges + ECN counts, per-family fields); `QuicPacketCodecTest` |

### RFC 8439 — ChaCha20, Poly1305, and AEAD Construction

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §2.3/§2.4 | ChaCha20 block function / stream cipher | ✅ Implemented | `QuicChaCha20` (IETF quarter-round, LE state); §2.3.2 block + A.1 keystream/block vectors in `QuicChaCha20Test` |
| §2.5 | Poly1305 (little-endian, p = 2^130 − 5) | ✅ Implemented | `QuicPoly1305`; all 11 Appendix A.3 vectors pinned in `QuicPoly1305Test` |
| §2.6.1 | One-time key generation (counter 0, first 32 bytes) | ✅ Implemented | `QuicAead.poly1305Key`; Appendix A.4 vectors in `QuicAeadTest` |
| §2.8 | AEAD_CHACHA20_POLY1305_IETF (counter-1 payload stream, MAC buffer) | ✅ Implemented | `QuicAead`; §2.8.2 + Appendix A.5 vectors in `QuicAeadTest` |

### RFC 9001 — Using TLS to Secure QUIC

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4 | TLS 1.3 integration with QUIC | ✅ Implemented | `QuicTlsEngine` wraps JDK `SSLEngine` for TLS 1.3, ALPN (h3), handshake data produce/consume for CRYPTO frames; `QuicTlsEngineTest` |
| §4.6 | 0-RTT early data | ✅ Implemented | `ZeroRttDemo`; `ZeroRttDemoTest` |
| §4.9 | Session resumption | ✅ Implemented | 0-RTT enabled via `Http3Config.enable0Rtt`; `ZeroRttDemoTest` |
| §5.1 | HKDF key schedule (HKDF-Expand-Label, key/iv/hp derivation) | ✅ Implemented | `QuicKeySchedule`; every Appendix A.1 value pinned in `QuicKeyScheduleTest` (incl. the A.1 printed HkdfLabel info form) |
| §5.2 | Initial keys (initial salt → initial secret → client/server initial keys) | ✅ Implemented | `QuicKeySchedule.initialKeys`; A.1 client/server secrets + key/iv/hp in `QuicKeyScheduleTest` |
| §5.3 | Nonce derivation (IV XOR packet number) | ✅ Implemented | `QuicHeaderProtection.nonce` (full packet number, left-padded); A.5 vector in `QuicHeaderProtectionTest` |
| §5.4 | Header protection masks (AES-ECB / ChaCha20) | ✅ Implemented | `QuicHeaderProtection.mask`; A.2/A.3/A.5 masks in `QuicHeaderProtectionTest` |
| §5.5 | Packet protection (protect/unprotect, sample at pn_offset+4) | ✅ Implemented | `QuicPacketProtection.protect/unprotect`; full A.2 (1200-byte client Initial), A.3 (135-byte server Initial) and A.5 (21-byte short-header) protected packets byte-identical in `QuicPacketProtectionTest` |
| §5.8 | Retry integrity (AES-128-GCM over ODCID ‖ Retry-minus-tag) | ✅ Implemented | `QuicPacketProtection.retryIntegrity`; A.4 tag in `QuicPacketProtectionTest` |

### RFC 9002 — QUIC Loss Detection and Congestion Control

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §5 | Loss detection | ✅ Implemented | `QuicLossDetection` with packet threshold (K=3), time threshold (9/8), RTT estimation (smoothed/variance/min/latest), per-packet-number-space tracking; `QuicLossDetectionTest` |
| §6 | Probe Timeout (PTO) | ✅ Implemented | `QuicLossDetection.computePto()` with exponential backoff, `onPtoExpired()`; `QuicLossDetectionTest` |
| §7 | Congestion control | ✅ Implemented | `QuicCongestionController` with Reno AIMD: slow start, congestion avoidance, recovery phase, persistent congestion, minimum window; `QuicCongestionControllerTest` |

### RFC 9204 — QPACK

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §3.1 | Static table (99 entries) | ✅ Implemented | `QpackStaticTable`; `QpackStaticTableTest` |
| §3.2 | Dynamic table | ✅ Implemented | `QpackDynamicTable`; `QpackDynamicTableTest` |
| §4.3 | Encoder stream | ✅ Implemented | `QpackEncoder` encoder instructions; `QpackEncoderTest` |
| §4.4 | Decoder stream | ✅ Implemented | `QpackDecoder` decoder instructions; `QpackDecoderTest` |
| §4.5 | Header block encoding/decoding | ✅ Implemented | `QpackEncoder/QpackDecoder`; `QpackEncoderTest`, `QpackDecoderTest` |
| §5 | Huffman encoding | ✅ Implemented | `QpackHuffman`; `QpackHuffmanTest` |

## Known Limitations
- TLS 1.3 integration uses JDK SSLEngine which operates at the TLS record level — the key schedule and packet-protection primitives are implemented and golden-vector-pinned (`QuicKeySchedule`, `QuicAead`, `QuicHeaderProtection`, `QuicPacketProtection`), but the live connection path (QuicConnection/QuicTlsEngine) does not yet apply per-packet encryption to packets sent/received; wiring the two is the next step of the socket effort
- QUIC transport runs over simulated UDP channels in tests, not true kernel-level UDP
- No real QUIC version negotiation between endpoints (the codec encodes/decodes Version Negotiation packets; the server endpoint does not generate them yet)
- No QUIC stateless reset support
- Connection migration is modeled at the API level but does not handle real network interface changes
- 0-RTT replay protection is simplified
- QUIC ACK frames support multiple ranges and ECN counts in the codec; loss-recovery ACK generation still emits the simplified single-range form

## Test Coverage Summary
- Total module tests: 477
- Test breakdown: quic=259, qpack=92, http3=59, server=15, client=16, feature=16, config=10, transport=9
- Key unit test classes: `QuicConnectionTest`, `QuicStreamTest`, `QuicStreamManagerTest`, `QuicFlowControlTest`, `QuicPacketCodecTest`, `QuicSettingsTest`, `QuicPoly1305Test`, `QuicAeadTest`, `QuicKeyScheduleTest`, `QuicHeaderProtectionTest`, `QuicPacketProtectionTest`, `QpackEncoderTest`, `QpackDecoderTest`, `QpackHuffmanTest`, `QpackStaticTableTest`, `QpackDynamicTableTest`, `Http3FrameCodecTest`, `Http3SettingsTest`, `Http3ConnectionTest`, `Http3ClientTest`, `Http3RequestAdapterTest`, `Http3ServerTest`
- Key demo test classes: `SimpleHttp3DemoTest`, `MultiplexingDemoTest`, `ServerPushDemoTest`, `ZeroRttDemoTest`, `ConnectionMigrationDemoTest`
- Sections fully covered: HTTP/3 framing (§7), QUIC stream states (§3), QUIC flow control (§4), QPACK static/dynamic table and Huffman (RFC 9204), QUIC packet types (§7/§17)
- Key areas needing improvement: wiring per-packet protection into the live connection path (the primitives are implemented), QUIC version negotiation, stateless reset, ECN, CUBIC congestion control
