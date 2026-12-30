# RTP Module -- Requirements

## Timeline Overview

- **Module Added**: June 2026
- **Tests**: 127
- **Dependencies**: blocks (DP/DF), service (lifecycle, virtual threads), media-common (SDP)
- **Standards**: RFC 3550 (RTP: A Transport Protocol for Real-Time Applications)

---

## Requirements

### RTP Packet Model
1. Represent RTP packets as immutable records: header (fixed fields + CSRC + extension) and payload
2. Fixed header: version (2), padding, extension, CC, marker, payload type (0-127), sequence number (0-65535), timestamp (32-bit unsigned), SSRC (32-bit unsigned)
3. CSRC list: 0 to 15 contributing source identifiers (32-bit unsigned each)
4. Header extension: 16-bit profile identifier and variable-length data (multiple of 4 bytes)
5. Validate all field ranges in record compact constructors
6. Defensive copying for byte array fields (payload, extension data)
7. Factory methods for common creation patterns: `RtpPacket.of()`, `RtpPacket.withMarker()`

### RTCP Packet Types
1. Sealed interface `RtcpPacket` with five permitted implementations: SenderReport, ReceiverReport, SourceDescription, Goodbye, ApplicationDefined
2. Sender Report (PT=200): SSRC, NTP timestamp (64-bit), RTP timestamp, sender packet count, sender octet count, reception report blocks (0-31)
3. Receiver Report (PT=201): SSRC, reception report blocks (0-31)
4. Source Description (PT=202): list of SDES chunks (1-31), each with SSRC and list of items
5. SDES item types: END (0), CNAME (1), NAME (2), EMAIL (3), PHONE (4), LOC (5), TOOL (6), NOTE (7), PRIV (8)
6. Goodbye (PT=203): list of SSRC/CSRC identifiers (1-31) with optional reason string (max 255 bytes)
7. Application-Defined (PT=204): SSRC, subtype (0-31), 4-character ASCII name, data (multiple of 4 bytes)
8. Reception Report block: SSRC, fraction lost (0-255), cumulative lost (24-bit signed), highest sequence number received, interarrival jitter, last SR timestamp, delay since last SR
9. Compound Packet: ordered list of RTCP packets; first must be SR or RR

### Binary Codec
1. RTP codec: encode RtpPacket to ByteBuffer and decode ByteBuffer to RtpPacket
2. Bit-level manipulation: first byte (V, P, X, CC), second byte (M, PT)
3. Handle 32-bit unsigned fields via `long` with masking (`& 0xFFFFFFFFL`)
4. Handle 16-bit unsigned fields via `int` with masking (`& 0xFFFF`)
5. Padding support: decode strips padding bytes indicated by last byte of padding
6. RTCP codec: encode/decode all 5 RTCP packet types with common 4-byte header (V, P, count, PT, length)
7. Compound packet codec: encode/decode multiple RTCP packets sequentially in a single ByteBuffer
8. SDES encoding: type + length + value for each item, END marker, 4-byte boundary padding
9. Goodbye encoding: SSRC list + optional length-prefixed reason with padding
10. APP encoding: SSRC + 4-byte ASCII name + data
11. Reject packets with unsupported version or invalid structure

### Session Management
1. Maintain participant table as ConcurrentHashMap indexed by SSRC
2. Generate local SSRC via SecureRandom (32-bit unsigned)
3. Automatic creation of local participant with CNAME on session creation
4. Lazy creation of remote participants on first packet (getOrCreateParticipant)
5. SSRC collision detection: compare incoming SSRC against local SSRC
6. SSRC collision resolution: generate new non-colliding SSRC
7. Prevent removal of local participant
8. Track session-level statistics: sender count, participant count, collision count

### Participant Statistics
1. Per-participant send statistics: packets sent, bytes sent
2. Per-participant receive statistics: packets received, bytes received
3. Track highest sequence number received (with wrap-around handling)
4. Track interarrival jitter estimate
5. Track packets lost count
6. Record last activity time and last SR received time
7. Sender flag: mark participant as sender after first sent packet
8. Thread-safe via AtomicLong, AtomicReference, and volatile fields

### RTCP Interval Calculator
1. Compute deterministic interval based on session bandwidth, participant/sender count, and role
2. RTCP bandwidth fraction: 5% of session bandwidth
3. Sender bandwidth fraction: 25% of RTCP bandwidth (when senders <= 25% of members)
4. Minimum interval: 5 seconds (2.5 for initial report)
5. Compute randomized interval: 0.5 to 1.5 times deterministic, divided by compensation factor e/(e-1)
6. Update average RTCP packet size via EWMA with weight 1/16
7. Track initial transmission state

### Jitter Buffer
1. Buffer incoming RTP packets ordered by sequence number
2. Handle 16-bit sequence number wrap-around in comparator
3. Detect and reject duplicate packets
4. Detect and reject late packets (sequence number below expected)
5. Handle capacity overflow by dropping oldest packet
6. Poll: return next expected sequence number packet
7. Skip: return next available packet (for missed deadlines)
8. Adaptive playout delay via EWMA (alpha=1/16), clamped to [minDelay, maxDelay]
9. Thread-safe via ReentrantLock for concurrent producer/consumer
10. Statistics: total received, total played, duplicates, late packets, overflows
11. Default settings: capacity=500, min delay=20ms, max delay=200ms

### UDP Transport
1. Paired UDP ports: even port for RTP, odd port (RTP+1) for RTCP per RFC 3550 Section 11
2. Bind to specified local address and port pair
3. Validate RTP port is even
4. Send and receive RTP data via DatagramChannel
5. Send and receive RTCP data via separate DatagramChannel
6. Maximum packet size: 1500 bytes
7. AutoCloseable with proper cleanup of both channels
8. Closed state check on all operations

### RTP Sender
1. Encode RTP packets via RtpCodec and send over transport
2. Update session statistics (local participant recordSent)
3. Send RTCP packets to destination RTCP port (RTP port + 1)
4. Track send statistics: packets sent, bytes sent

### RTP Receiver
1. Run receive loop on virtual thread (Thread.ofVirtual)
2. Decode incoming packets via RtpCodec
3. Check for SSRC collision and drop colliding packets
4. Update participant table and statistics
5. Insert packets into jitter buffer
6. Notify consumer callback for accepted packets
7. Graceful shutdown via AtomicBoolean flag and thread interrupt
8. Handle IOException and decode exceptions without crashing the loop

---

## Related Documentation

- [Module README](../README.md) | [Architecture](ARCHITECTURE.md) | [Compliance](COMPLIANCE.md)
- [Root README](../../../README.md) | [Root Architecture](../../../doc/ARCHITECTURE.md)

---

**Last Updated**: 2026-07-06

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` / `doc/ARCHITECTURE.md` — the jitter buffer is a FIXED-CAPACITY circular buffer (`RtpPacket[]` + parallel `int[]` sequence array) with wrap-around-aware duplicate/late checks (`seqCompare`), not a TreeMap; the transport is a BLOCKING `DatagramChannel` for both channels (never reconfigured non-blocking) with the receive loop parked on a virtual thread; the thread-safety table names the `ReentrantLock` guarding the circular-buffer arrays.

## 2026-12-24: D1–D8 module fixes + live ffmpeg H.264 RTP interop (interops-ext effort, task #26)

- **D1 per-SSRC jitter buffers** — `RtpReceiver` now builds ONE `JitterBuffer` per arriving SSRC from a constructor template (RFC 3550 §3.6/§6.4.2: reordering, duplicate/late and jitter are per-synchronization-source state). The old single shared buffer let a stray foreign-SSRC datagram corrupt the stream's sequence space; stray SSRCs are REAL on shared ports (observed in every live capture). Pinned by the receiver E2E and the live interop's foreign-SSRC isolation test (200 injected foreign datagrams, stream duplicate/late counts stay zero).
- **D2 real A.8 interarrival jitter** — `JitterBuffer` computes the RFC 3550 A.8 EWMA (alpha=1/16) of `|Δarrival − Δtimestamp|` in media-clock ticks: the arrival instant is converted ns→ticks with the buffer's `clockRateHz` (the SDP rtpmap clock) via a package-private clock seam; ACCEPTED packets only (a duplicate is a retransmission); published to `RtpParticipant` for the RR jitter field. BEFORE the fix, A.8 was never computed, yet the compliance matrix claimed "✅ Implemented" citing `JitterBuffer.adaptDelay()` — a DIFFERENT playout-delay EWMA. The false line is corrected and the two mechanisms separated in ARCHITECTURE/AGENTS/COMPLIANCE (the smnp "assumed, not verified" shape this project must not repeat).
- **D3 receiver E2E** — new `RtpReceiverE2ETest` drives the real UDP receive loop over loopback: decode path, per-source isolation, duplicate-not-delivered, garbage tolerance.
- **D4 real RFC 8.2 collision resolution** — `resolveCollision` replaces the local participant with a new non-colliding SSRC, preserving the CNAME, and updates `localSsrc`; the test asserts the local SSRC actually changes.
- **D7 codec buffer pool removal** — `RtpCodec.encode` allocates a FRESH buffer per call and returns it to the caller; the broken shared pool let concurrent encoders overwrite in-flight bytes.
- **D8 SO_REUSEADDR on `RtpTransport`** — the channels are bound with the flag so a wildcard bind coexists with a host-side relay socket holding a loopback alias of the port (Colima's grpc forwarder holds `127.0.0.1:51060`); without it the receiver could not start on such a host (EADDRINUSE, verified empirically). Pinned by `RtpTransportTest.testBindCoexistsWithLoopbackAlias`.
- **Live interop** — `RtpInteropTest` (interop-infra group) receives the real H.264 RTP stream from the ffmpeg reference (REVERSE direction: the container publishes to `host.docker.internal:51060`, the test binds the host port). The 100-packet sample asserts the wire contract: contiguous 16-bit circular sequence span, timestamp steps exact multiples of 3600 ticks (25 fps / 90 kHz), NAL frame-start bytes per RFC 6184 (STAP-A/FU-A, SPS/PPS), marker semantics (marker only on the final fragment of a frame; a complete frame boundary ends marked), ≤1% in-transit loss (an environmental vnet drop; codec defects corrupt FIELDS and are asserted at 100%), duplicate/late zero, and A.8 `participant.jitter()` in range. RTCP stays GOLDEN-PINNED: the ffmpeg rtp muxer sends RTP only (no RTCP, not even BYE) — RTCP is verified against the RFC normative layouts, documented as such in COMPLIANCE.md's verification-level legend (live vs golden-pinned vs unit).
- **Verification** — `:lego-flow-rtp:test` 127/127 green; interop-infra group 30/30 green in TWO genuine runs (`--rerun-tasks`; XML timestamps reconciled per class — a fresh-looking XML does not prove a run). Test count 126 → 127 (the SO_REUSEADDR pin); README badge updated.
- **Documentation** — module `doc/specs/README.md` (local RFC 3550/3551/6184 copies + source URLs + frozen wire facts incl. ffmpeg 9.1 live observations); ARCHITECTURE.md (per-SSRC state, A.8, playout-delay separation, SO_REUSEADDR); COMPLIANCE.md (A.8 line fix + live references + verification-level legend); AGENTS.md invariants; `interop-tests/AGENTS.md` Colima recreate-before-run rule; `interop-tests/doc/ci-groups.md` group/isolation/tag updates; run record in `interop-tests/doc/plans/WIP.md`.

## 2026-12-24: the D8 loopback-alias pin was EADDRINUSE on Linux — cross-kernel SO_REUSEADDR semantics (CI 139166789010)

- **Found in CI run 139166789010** (normal test run, part c, ubuntu kernel 6.8): `RtpTransportTest.testBindCoexistsWithLoopbackAlias` failed with `BindException: Address already in use` at `RtpTransport.bind`. The test pins D8 (the transport's wildcard bind coexists with a host-side relay holding a loopback alias of the port) and passed locally on macOS — the failure was in the TEST FIXTURE: it pre-binds the alias socket `127.0.0.1:20010` WITHOUT `SO_REUSEADDR`, then the transport (wildcard + the flag) binds. The Linux kernel requires the flag on BOTH members of a wildcard+specific UDP pair; the macOS/BSD kernel is lenient (the new socket's flag suffices) — so the fixture passed locally and failed on CI. Classification per the Flake-Fix Discipline: environmental coupling (a platform socket-semantics divergence), fixed structurally — no retry, no budget.
- **Evidence gate** — reproduced in a Linux container on kernel 6.8.0-117-generic (the CI runner's family) before touching the test: alias without the flag + wildcard with the flag → EADDRINUSE (the exact CI signature); alias WITH the flag + wildcard with the flag → OK; no alias → OK. The real relay socket (Colima's grpc forwarder) carries the flag — the fixture now matches the real relay instead of a macOS-only idealization of it.
- **Fix** — the test's alias channel sets `StandardSocketOptions.SO_REUSEADDR` before binding.
- **Verification** — `:lego-flow-rtp:test` 127/127 green (fresh per-class XML, RtpTransportTest 6/6).

## 2026-12-30: doc/specs pin — doc/specs navigation link added (task #48)

doc/specs is pre-existing (RFC 3550/3551/6184 + the COMPLIANCE pointer); the README.md Documentation-section spec link was the only missing piece.
