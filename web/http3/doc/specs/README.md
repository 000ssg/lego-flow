# Pinned Specification Texts (source of truth)

Local copies of the RFCs that the `quic/` and `qpack/` packages
implement. Code and tests cite these files' section numbers as the
evidence anchors; when the implementation and a pinned text disagree,
the pinned text wins and the implementation is fixed (Protocol Fix
Discipline — "the docs say" is not evidence, the spec text is).

## Originals (source of truth)

| Reference | Canonical URL | Pinned copy |
|-----------|---------------|-------------|
| RFC 8439 — ChaCha20, Poly1305 and the AEAD Construction | <https://www.rfc-editor.org/rfc/rfc8439.txt> | [rfc8439.txt](rfc8439.txt) |
| RFC 9000 — QUIC: A UDP-Based Multiplexed and Secure Transport | <https://www.rfc-editor.org/rfc/rfc9000.txt> | [rfc9000.txt](rfc9000.txt) |
| RFC 9001 — Using TLS to Secure QUIC | <https://www.rfc-editor.org/rfc/rfc9001.txt> | [rfc9001.txt](rfc9001.txt) |
| RFC 8446 — The Transport Layer Security (TLS) Protocol Version 1.3 | <https://www.rfc-editor.org/rfc/rfc8446.txt> | [rfc8446.txt](rfc8446.txt) |
| RFC 8448 — Example Handshake Traces for TLS 1.3 | <https://www.rfc-editor.org/rfc/rfc8448.txt> | [rfc8448.txt](rfc8448.txt) |
| RFC 7748 — X25519 Function for Diffie-Hellman | <https://www.rfc-editor.org/rfc/rfc7748.txt> | fetched per-need (the §5 ladder is implemented in `QuicTls13Ecdhe` and pinned by the RFC 8448 trace values) |

## Spec facts used in implementation and tests (evidence anchors)

| Fact | Pin | Used by |
|------|-----|---------|
| Long header: Header Form 0x80, Fixed Bit 0x40, **Long Packet Type in mask 0x30** (0=Initial, 1=0-RTT, 2=Handshake, 3=Retry), type-specific bits in 0x0f | rfc9000.txt §17.2 (Figure 13) | `QuicPacketCodec` encode/decode; `QuicPacketCodecTest.testDecodeFirstByteTypeRegression` |
| Initial packet: Token Length + Token between SCID and Length; server MUST set Token Length 0 | rfc9000.txt §17.2.2 (Figure 15) | `QuicPacketCodec`; `testInitialGoldenVectorEncodeAndDecode` |
| Retry packet: **no Packet Number, no Length field**; Retry Token terminated by the 16-byte (128-bit) Retry Integrity Tag; Unused(4) arbitrary | rfc9000.txt §17.2.5 (Figure 18) | `QuicPacketCodec.encodeRetry/decodeLongHeader`; `testRetryGoldenVector` |
| Version Negotiation: version field 0, first byte carries only the SHOULD-fixed bit, CIDs up to 2040 bytes, payload = list of 32-bit versions | rfc9000.txt §17.2.1 (Figure 14) | `QuicPacketCodec.encodeVersionNegotiation`; `testVersionNegotiationGoldenVector` |
| 1-RTT short header: Fixed Bit, Spin, Reserved, Key Phase, PN Length; DCID without a length byte (length known from the peer) | rfc9000.txt §17.3.1 (Figure 19) | `QuicPacketCodec.encodeOneRtt/decodeOneRtt`, `setShortHeaderCidLength` |
| Connection IDs 0..20 bytes in v1 long headers; endpoints MUST drop a long header with a CID length > 20 | rfc9000.txt §17.2 | `QuicPacketCodec.readCid/putCid` |
| Length field covers Packet Number + packet payload | rfc9000.txt §17.2 (Packet Number Length / Length discussion) | two-stage encode in `QuicPacketCodec.encodeLong` |
| Variable-length integers: 1/2/4/8-byte forms, prefix in the top two bits; A.1 sample values 0x25→37, 0x7bbd→15293, 0x9d7f3e7d→494878333, 0xc2197c5eff14e88c→151288809941952652 | rfc9000.txt §16, Appendix A.1 | `QuicPacketCodec.encodeVarInt/decodeVarInt/varintBytes`; `QuicPacketCodecTest` varint goldens |
| STREAM frame: type 0x08..0x0f with flag bits OFF=0x04, LEN=0x02, FIN=0x01; absent LEN means data extends to end of packet | rfc9000.txt §19.8 (Figure 32) | `QuicFrame.Stream`; `testStreamFrameFlagCombinations`, `testStreamFrameWithoutLenFlagConsumesPacketRemainder` |
| ACK frame: types 0x02 (no ECN) / 0x03 (ECN); ACK Range Count = number of ranges after the first; ECN = three varints | rfc9000.txt §19.3, §19.3.1, §19.3.2 (Figures 25-27) | `QuicFrame.Ack`; `testAckFrameGoldenVectorWithEcn` |
| CRYPTO: offset + length + cryptodata; no FIN | rfc9000.txt §19.6 (Figure 30) | `QuicFrame.Crypto`; `testCryptoFrameGoldenVector` |
| CONNECTION_CLOSE: 0x1c (error + frame type + reason) / 0x1d (error + reason, 0-RTT/1-RTT only) | rfc9000.txt §19.19 (Figure 43) | `QuicFrame.ConnectionClose/App`; golden tests |
| NEW_CONNECTION_ID: sequence, retire-prior-to, 1-byte CID length (1..20), CID, 128-bit stateless reset token | rfc9000.txt §19.15 (Figure 39) | `QuicFrame.NewConnectionId`; `testNewConnectionIdGoldenVector` |
| PADDING/PING/HANDSHAKE_DONE: single type byte, no content | rfc9000.txt §19.1, §19.2, §19.20 | `QuicFrame.Padding/Ping/HandshakeDone` |
| HkdfLabel info form: `uint16(Length) ‖ uint8(label-len) ‖ "tls13 "++label ‖ uint8(context-len)` (the A.1 printed byte strings — NOT the classic RFC 8446 layout, which fails the client_initial_secret golden) | rfc9001.txt A.1 | `QuicKeySchedule.labelInfo`; `QuicKeyScheduleTest` label-info + secret goldens |
| Initial salt 38762cf7…; initial_secret = HKDF-Extract(salt, DCID); client/server initial secrets + key/iv/hp (16/12/16) | rfc9001.txt §5.2, A.1 | `QuicKeySchedule.initialKeys`; `QuicKeyScheduleTest` |
| 1-RTT-style derivation: key/iv/hp from a TLS secret (32 B) + "quic ku" key update | rfc9001.txt A.5 | `QuicKeySchedule.deriveAeadKeys/keyUpdate`; `QuicKeyScheduleTest` |
| Retry constants: derived from the fixed retry secret d9c9943e… with "quic key"/"quic iv" | rfc9001.txt §5.8 | `QuicKeySchedule.retryIntegrityKey/Nonce`; `QuicKeyScheduleTest` |
| Nonce = IV XOR full packet number left-padded to 12 bytes; sample = 16 bytes of the protected packet at offset pn_offset + 4; long header masks byte 0 low 4 bits, short low 5 | rfc9001.txt §5.3/§5.4/§5.5 | `QuicHeaderProtection`; `QuicHeaderProtectionTest` |
| Protected-packet goldens: A.2 client Initial (1200 B, 4-byte PN at 18), A.3 server Initial (135 B, 2-byte PN at 18), A.5 short header (21 B, 3-byte PN at 1, pn 654360564 truncated), A.4 Retry tag (AES-128-GCM over ODCID ‖ Retry-minus-tag, empty plaintext) | rfc9001.txt A.2-A.4 | `QuicPacketProtection`; `QuicPacketProtectionTest` (byte-identical) |
| ChaCha20-Poly1305: LE Poly1305 (p = 2^130 − 5), counter-0 one-time key, counter-1 payload stream, MAC buffer `AAD ‖ pad16 ‖ C ‖ pad16 ‖ le64 ‖ le64` | rfc8439.txt §2.5-§2.8, A.3-A.5 | `QuicPoly1305`, `QuicAead`, `QuicChaCha20`; `QuicPoly1305Test`, `QuicAeadTest` |
| TLS 1.3 handshake messages: ClientHello/ServerHello/EncryptedExtensions/Certificate/CertificateVerify/Finished/NewSessionTicket wire layouts; the §3 trace messages pinned byte-for-byte (196/90/40/445/136/36/36 octets) | rfc8446.txt §5, §6, §7.4; rfc8448.txt §3 | `QuicTls13Messages`; `QuicTls13MessagesTest` (parse field-by-field + round-trips) |
| Transcript = Hash over the message concatenation (running digest, never re-hashed per message); the §7.1 key schedule with the two-step master secret; the finished-key BaseKey = the signer's handshake traffic secret | rfc8446.txt §4.4.1, §7.1, §7.3 | `QuicTls13Transcript`, `QuicKeySchedule`; `QuicTls13ScheduleTest` (every §3 trace value at its transcript state) |
| x25519: the §5 scalar multiplication (clamped scalar, a24 = 121665, cswap ladder); public key = `X25519(k, u=9)` — the base point enters as its u-coordinate 9 only, no base-point encoding | RFC 7748 §5-§6 (rfc7748.txt); rfc8448.txt §3 trace key pair | `QuicTls13Ecdhe`; `QuicTls13EcdheTest` (the trace private keys derive the trace public keys; the trace DHE both ways) |
| The §3 trace Certificate: the spec's Section 3 print (line 388) carries a one-byte shift in the certificate body (invalid ASN.1); the later prints are valid — the golden pins the valid print (self-signature verified) | rfc8448.txt §3 | `QuicTls13Golden.CERTIFICATE_WIRE` (provenance recorded in the constant's javadoc); `QuicTls13MessagesTest` |
| Protected pnLen: byte 0's low two bits are protected in BOTH header forms — the receiver runs the bounded 4→1 candidate search (unmasked byte-0 self-consistency + the AEAD tag as the final verifier); a wrong candidate discards, never closes | rfc9000.txt §17.2 | `QuicUdpEndpoint.unpack`; `QuicUdpEndpointTest` |
| Minimum sample length: the protected packet must reach pn_offset + 20 (the 16-byte sample includes the 16-byte AEAD tag) — small frames pad with PADDING (1 wire byte each) | rfc9001.txt §5.5 | `QuicUdpEndpoint.emit`; `QuicUdpEndpointTest` |
| Full packet number reconstruction: the candidate whose low 8·pnLen bits match the wire pn, within ±2^(8·pnLen−1) of the largest received — out-of-window discards | rfc9001.txt §5.3 | `QuicUdpEndpoint.reconstructPacketNumber`; `QuicUdpEndpointTest` |
| PTO = srtt + max(4·var, 1) + maxAckDelay (1022 ms at the RFC 9002 defaults 333/166/25), exponential backoff per PTO | RFC 9002 §6.2 (the `QuicLossDetection` class + `QuicLossDetectionTest`; the live driver pinned in `QuicUdpEndpointTest`) | `QuicUdpEndpoint` recovery loop (explicit `LongSupplier` clock seam) |

## Spec version vs. implementation status

- **Wire format (C1)** — RFC 9000 §16/§17/§19 packet and frame layouts:
  implemented and pinned with spec-derived golden vectors. Live
  cross-implementation vectors (Caddy client role, aioquic server role)
  are added by the interop commit.
- **Cryptographic protection (C2)** — RFC 9001 §5 key schedule, packet
  and header protection, Retry integrity tag: implemented
  (`QuicKeySchedule`, `QuicAead`, `QuicPoly1305`, `QuicHeaderProtection`,
  `QuicPacketProtection`), pinned by the A.1-A.5 + RFC 8439 golden
  vectors. Applied by the live `QuicUdpEndpoint` (C4).
- **TLS 1.3 over CRYPTO (C3)** — RFC 8446 §4-§8 (the QUIC profile of
  RFC 9001 §8) + RFC 7748 x25519: implemented as the self-contained
  `QuicTlsHandshake` + `QuicTls13*` primitives, pinned by the RFC 8448
  Section 3 trace (all key-schedule values, the trace key pair, and
  the seven wire messages byte-exact against `rfc8448.txt`). Applied by
  the live `QuicUdpEndpoint` (C4).
- **Live endpoint (C4)** — RFC 9000 §17.2 (the protected pnLen) +
  RFC 9001 §5.3/§5.5 (full-PN reconstruction, the minimum sample
  length) + RFC 9002 (loss detection / PTO / congestion on the live
  cycle): implemented in `QuicUdpEndpoint` over the `QuicDatagramSink`
  seam — the protected pnLen recovered by the bounded 4→1 candidate
  search (byte-0 self-consistency + the AEAD tag as final verifier),
  PADDING up to the sample minimum, the CRYPTO stream continuation
  offsets, and the RFC 9002 recovery loop (explicit clock seam).
  Pinned by `QuicUdpEndpointTest` (8 tests: real-kernel-UDP loopback
  handshake + stream round trip, the dropped post-ServerHello flight
  recovering through the live retransmission path, the 20 KB
  congestion-gated round trip, the pnLen search + out-of-window
  discard, the 1022 ms PTO with 2× backoff, the stream reassembly).
