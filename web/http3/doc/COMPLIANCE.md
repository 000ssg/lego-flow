# HTTP/3 Compliance Report

## Specifications Covered
- RFC 9114 — HTTP/3
- RFC 9000 — QUIC: A UDP-Based Multiplexed and Secure Transport
- RFC 9001 — Using TLS to Secure QUIC
- RFC 8446 — The Transport Layer Security (TLS) Protocol Version 1.3
- RFC 7748 — X25519 Function for Diffie-Hellman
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
| §4/§6.2/§7.2/§8 (live) | The live session over the channel-manager-driven service branch | ✅ Implemented | `Http3UdpConnection` + `Http3ServerService` / `Http3ClientService`: the control stream (type ‖ SETTINGS, left open) + QPACK streams, request/response HEADERS+DATA on FIN'd bidirectional streams, incremental unidirectional parsing, 7-test L3 E2E over real kernel loopback UDP (`Http3ServiceBranchE2ETest`) |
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

### RFC 8446 — TLS 1.3 (the QUIC profile of RFC 9001 §8)

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4.4.1 | Transcript hash (Hash over the message concatenation) | ✅ Implemented | `QuicTls13Transcript` (running digest, never re-hashed); the §3 trace transcript states pinned in `QuicTls13ScheduleTest` |
| §5 | Handshake messages (ClientHello/ServerHello/EE/Certificate/CertificateVerify/Finished/NewSessionTicket) | ✅ Implemented | `QuicTls13Messages` (parse + serialize); the RFC 8448 §3 wire messages pinned byte-for-byte in `QuicTls13MessagesTest` |
| §6.1/§6.2 | ClientHello/ServerHello fields, key_share selection | ✅ Implemented | suite order, SNI, supported versions/groups, signature schemes parsed field-by-field from the spec's own bytes; non-x25519 key share → alert 40 in `QuicTlsHandshakeTest` |
| §6.7/§6.8 | Certificate + CertificateVerify (signature verification) | ✅ Implemented | `QuicTls13Signature` (ECDSA P-256/P-384, RSA-PSS) over the transcript-hash message; `QuicTls13Trust` pinned/system policies (alerts 42/120 pinned in `QuicTlsHandshakeTest`) |
| §6.9/§6.10 | Finished verify_data (length = the negotiated hash) | ✅ Implemented | `QuicTlsHandshake` verification; tamper → alert 51 pinned in `QuicTlsHandshakeTest` |
| §7.1 | Key schedule (derived/handshake/master two-step/application/exporter/resumption secrets) | ✅ Implemented | `QuicKeySchedule` (cipher-suite-hash-parameterized, transcript context); every RFC 8448 §3 value pinned in `QuicTls13ScheduleTest` |
| §7.4 | (EC)DHE = X25519 for QUIC | ✅ Implemented | `QuicTls13Ecdhe` — self-contained RFC 7748 §5 ladder (clamped scalar, a24 = 121665), public key = `X25519(k, u=9)` (RFC 7748 §6 — no base-point encoding); the trace key pair pinned in `QuicTls13EcdheTest` |
| §8 | The QUIC profile: no PSK in the initial flight, NewSessionTicket with quic_transport_parameters | ✅ Implemented | `QuicTlsHandshake` five-flight state machine (incl. the server-transport-parameter ticket per RFC 9001 §8.2); full handshake + per-phase key agreement both ways in `QuicTlsHandshakeTest` |
| §12 | Alerts | ✅ Implemented | `QuicTlsException.alert` (RFC 8446 §6 codes; mapped to CRYPTO_ERROR `0x0100 + alert` per RFC 9001 §4.8); the 51/42/120/40/80 paths pinned |

### RFC 7748 — X25519

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §5 | The X25519 scalar multiplication (clamping, a24 ladder) | ✅ Implemented | `QuicTls13Ecdhe.x25519` (self-contained, little-endian); the trace pair's derive/shared values pinned in `QuicTls13EcdheTest` (plus the RFC 9001 §5.2 initial keys, which share the ladder) |
| §6 | Public key derivation `X25519(a, 9)` | ✅ Implemented | the trace private keys derive the trace public keys, pinned in `QuicTls13EcdheTest` |

### RFC 9001 — Using TLS to Secure QUIC

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §4 | TLS 1.3 integration with QUIC | ✅ Implemented | self-contained `QuicTlsHandshake` (RFC 8446 §5-§8 above) drives the CRYPTO-frame flight sequence; `QuicTls13CryptoStream` reassembles RFC 9000 §12 CRYPTO frames (out-of-order, retransmit, framing); `QuicTlsHandshakeTest`; the SSLEngine-based `QuicTlsEngine` remains the superseded prototype path (`QuicTlsEngineTest`) |
| §4.6 | 0-RTT early data | ✅ Implemented | `ZeroRttDemo`; `ZeroRttDemoTest` |
| §4.9 | Session resumption | ✅ Implemented | 0-RTT enabled via `Http3Config.enable0Rtt`; `ZeroRttDemoTest` |
| §5.1 | HKDF key schedule (HKDF-Expand-Label, key/iv/hp derivation) | ✅ Implemented | `QuicKeySchedule`; every Appendix A.1 value pinned in `QuicKeyScheduleTest` (incl. the A.1 printed HkdfLabel info form) |
| §5.2 | Initial keys (initial salt → initial secret → client/server initial keys) | ✅ Implemented | `QuicKeySchedule.initialKeys`; A.1 client/server secrets + key/iv/hp in `QuicKeyScheduleTest` |
| §5.3 | Nonce derivation (IV XOR packet number) | ✅ Implemented | `QuicHeaderProtection.nonce` (full packet number, left-padded); A.5 vector in `QuicHeaderProtectionTest` |
| §5.4 | Header protection masks (AES-ECB / ChaCha20) | ✅ Implemented | `QuicHeaderProtection.mask`; A.2/A.3/A.5 masks in `QuicHeaderProtectionTest` |
| §5.5 | Packet protection (protect/unprotect, sample at pn_offset+4) | ✅ Implemented | `QuicPacketProtection.protect/unprotect`; full A.2 (1200-byte client Initial), A.3 (135-byte server Initial) and A.5 (21-byte short-header) protected packets byte-identical in `QuicPacketProtectionTest` |
| §5.3/§5.5 (live) | Full-PN reconstruction (largest-received window) + the minimum sample length on the live path | ✅ Implemented | `QuicUdpEndpoint`: the protected pnLen is recovered by the bounded 4→1 candidate search (pnLen is PROTECTED in both header forms — RFC 9000 §17.2), byte-0 self-consistency + the AEAD tag as final verifier, a wrong candidate discards (never closes); packets are padded with PADDING frames until the sample fits (small frames: PING, HANDSHAKE_DONE, ACK); out-of-window reconstruction discards; `QuicUdpEndpointTest` (2-/4-byte pn fields, wrong-nonce discard, out-of-window discard) |
| §5.2 (live) | Sender-keyed Initial keys per direction | ✅ Implemented | `QuicUdpEndpoint.sendProtectKeys/receiveProtectKeys` (the sender's initial secret derives the flight's keys, the receiver derives the SAME key from the same ODCID); full live handshake in `QuicUdpEndpointTest` |
| §5.8 | Retry integrity (AES-128-GCM over ODCID ‖ Retry-minus-tag) | ✅ Implemented | `QuicPacketProtection.retryIntegrity`; A.4 tag in `QuicPacketProtectionTest` |

### RFC 9002 — QUIC Loss Detection and Congestion Control

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §5 | Loss detection | ✅ Implemented | `QuicLossDetection` with packet threshold (K=3), time threshold (9/8), RTT estimation (smoothed/variance/min/latest), per-packet-number-space tracking; `QuicLossDetectionTest`; wired to the live send/receive cycle in `QuicUdpEndpoint` (ACK processing credits the window, lost packets are retransmitted with their frames) — the dropped post-ServerHello flight recovers through the live retransmission path in `QuicUdpEndpointTest` |
| §6 | Probe Timeout (PTO) | ✅ Implemented | `QuicLossDetection.computePto()` with exponential backoff, `onPtoExpired()`; `QuicLossDetectionTest`; driven live by the `QuicUdpEndpoint` recovery virtual thread (explicit clock seam) — the 1022 ms PTO value and the 2× backoff pinned in `QuicUdpEndpointTest` |
| §7 | Congestion control | ✅ Implemented | `QuicCongestionController` with Reno AIMD: slow start, congestion avoidance, recovery phase, persistent congestion, minimum window; `QuicCongestionControllerTest`; the 10×1200 B initial window gates 1-RTT stream data in `QuicUdpEndpoint` (queued data drains on ACK credit — 20 KB round trip pinned in `QuicUdpEndpointTest`; handshake data exempt per §7.2) |

### RFC 9204 — QPACK

| Section | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| §3.1 | Static table (99 entries) | ✅ Implemented | `QpackStaticTable`; `QpackStaticTableTest` |
| §3.2 | Dynamic table | ✅ Implemented | `QpackDynamicTable`; `QpackDynamicTableTest` |
| §4.3 | Encoder stream | ✅ Implemented | `QpackEncoder` encoder instructions; `QpackEncoderTest` |
| §4.4 | Decoder stream | ✅ Implemented | `QpackDecoder` decoder instructions; `QpackDecoderTest` |
| §4.5 | Header block encoding/decoding | ✅ Implemented | `QpackEncoder/QpackDecoder`; `QpackEncoderTest`, `QpackDecoderTest` |
| §5 | Huffman encoding | ✅ Implemented | `QpackHuffman`; `QpackHuffmanTest` |
| §4 (live) | Encoder instructions + Section Acknowledgment over the live endpoint | ✅ Implemented | `Http3UdpConnection`: encoder instructions flushed to the local encoder stream BEFORE the referencing header block, the peer's instructions fed to `QpackDecoder.processEncoderInstructions`, a Section Acknowledgment after each decoded section — live in `Http3ServiceBranchE2ETest` (the Insert Count Increment signal is not sent — Known Limitations) |

## Known Limitations
- The live UDP endpoint (`QuicUdpEndpoint`) composes every golden-pinned primitive (C1 codec, C2 packet protection, C3 self-contained TLS 1.3) into the live send/receive path — the full handshake, stream data, and RFC 9002 loss recovery / congestion gating run over real kernel loopback UDP and an in-process cross-wired pair (`QuicUdpEndpointTest`) — and the channel-manager-driven service branch runs it through the service layer (`Http3ServerService` / `Http3ClientService`, demux by DCID, the 7-test L3 E2E in `Http3ServiceBranchE2ETest`). The legacy `QuicConnection` prototype (the simulated `completeSimulatedHandshake` path) remains for the `Http3Server`/`Http3Client` API surface; the live cross-implementation interop (Caddy client role, aioquic server role) is the next step of the socket effort
- The in-process cross-wired pair runs over a simulated datagram queue (cross-wired `LinkedBlockingQueue` sinks); the loopback E2E test runs true kernel-level UDP (`DatagramChannel`)
- No real QUIC version negotiation between endpoints (the codec encodes/decodes Version Negotiation packets; the server endpoint does not generate them yet)
- No QUIC stateless reset support (unknown destination CIDs are dropped — the server demux's only answer to a stale/migrated connection is silence)
- The QPACK Insert Count Increment signal is not sent by the live session (the decoder operates at insertion point 0, compatible with peers that do send it; exercised by C6 cross-implementation interop)
- The server does not segment stream frames to the peer's advertised max (datagrams are sent whole; loopback has a large path MTU) and does not send server push (`PUSH_PROMISE`) — the codec + legacy `QuicConnection` support both at the frame level
- Connection migration is modeled at the API level but does not handle real network interface changes
- 0-RTT replay protection is simplified
- The live endpoint emits multi-range ACKs (contiguous runs merged in `QuicUdpEndpoint.buildAckRanges`); the legacy `QuicConnection` path still emits the simplified single-range form

## Test Coverage Summary
- Total module tests: 534
- Test breakdown: quic=310, qpack=92, http3=59, server=15, client=16, service=7, feature=16, config=10, transport=9
- Key unit test classes: `QuicConnectionTest`, `QuicStreamTest`, `QuicStreamManagerTest`, `QuicFlowControlTest`, `QuicPacketCodecTest`, `QuicSettingsTest`, `QuicPoly1305Test`, `QuicAeadTest`, `QuicKeyScheduleTest`, `QuicHeaderProtectionTest`, `QuicPacketProtectionTest`, `QuicTlsHandshakeTest`, `QuicTls13MessagesTest`, `QuicTls13EcdheTest`, `QuicTls13ScheduleTest`, `QuicTls13CryptoStreamTest`, `QuicUdpEndpointTest`, `QpackEncoderTest`, `QpackDecoderTest`, `QpackHuffmanTest`, `QpackStaticTableTest`, `QpackDynamicTableTest`, `Http3FrameCodecTest`, `Http3SettingsTest`, `Http3ConnectionTest`, `Http3ClientTest`, `Http3RequestAdapterTest`, `Http3ServerTest`
- Key E2E test classes: `QuicUdpEndpointTest` (live loopback + in-process cross-wired), `Http3ServiceBranchE2ETest` (the service branch over the manager-driven datapath)
- Key demo test classes: `SimpleHttp3DemoTest`, `MultiplexingDemoTest`, `ServerPushDemoTest`, `ZeroRttDemoTest`, `ConnectionMigrationDemoTest`
- Sections fully covered: HTTP/3 framing (§7), QUIC stream states (§3), QUIC flow control (§4), QPACK static/dynamic table and Huffman (RFC 9204), QUIC packet types (§7/§17), the live endpoint path (RFC 9001 §5.2/§5.3/§5.5, RFC 9002) and the live service-branch session (RFC 9114 §4/§6.2/§8)
- Key areas needing improvement: the QPACK Insert Count Increment, QUIC version negotiation, stateless reset, ECN, CUBIC congestion control, MTU-based stream-frame segmentation
