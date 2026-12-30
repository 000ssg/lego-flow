# media / rtp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Module Purpose

The `rtp` module implements RTP (Real-time Transport Protocol) and RTCP (RTP Control Protocol) as defined in RFC 3550. It provides packet encoding/decoding, session management with SSRC tracking, adaptive jitter buffering, and UDP transport with paired RTP/RTCP ports. Built on the `service` module for UDP transport and `blocks` for data processing primitives.

## Key Classes

- `RtpPacket` -- complete RTP packet (header + payload), immutable record
- `RtpHeader` -- fixed header with CSRC list and optional header extension (12+ bytes)
- `HeaderExtension` -- profile-specific header extension (RFC 3550 Section 5.3.1)
- `RtcpPacket` -- sealed interface for all RTCP packet types (SR, RR, SDES, BYE, APP)
- `CompoundPacket` -- compound RTCP packet (must begin with SR or RR)
- `RtpCodec` -- binary codec for RTP packets to/from ByteBuffer
- `RtcpCodec` -- binary codec for RTCP packets to/from ByteBuffer (including compound)
- `RtpSession` -- session state: participant table, SSRC collision detection, statistics
- `RtpParticipant` -- per-SSRC participant with sender/receiver statistics and jitter tracking
- `RtcpIntervalCalculator` -- RTCP transmission interval per RFC 3550 Section 6.3
- `JitterBuffer` -- adaptive jitter buffer with reordering, duplicate/late detection, overflow handling, and the per-source RFC 3550 A.8 interarrival jitter estimate (media-clock aware)
- `RtpTransport` -- paired UDP channels for RTP (even port) and RTCP (odd port), bound with `SO_REUSEADDR`
- `RtpSender` -- encodes and sends RTP/RTCP packets over UDP (fresh buffer per encode call — never pools)
- `RtpReceiver` -- virtual-thread receiver loop with decode, collision check, per-SSRC jitter buffer insertion, A.8 jitter publication to the participant

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `packet` | RTP packet model: `RtpPacket`, `RtpHeader`, `HeaderExtension` -- immutable records with validation |
| `rtcp` | RTCP packet types: `SenderReport`, `ReceiverReport`, `SourceDescription`, `Goodbye`, `ApplicationDefined`, `CompoundPacket`, `ReceptionReport`, `SdesChunk`, `SdesItem` |
| `codec` | Binary codecs: `RtpCodec` (encode/decode RTP), `RtcpCodec` (encode/decode all RTCP types including compound packets) |
| `session` | Session management: `RtpSession` (participant table, SSRC collision), `RtpParticipant` (per-SSRC stats), `RtcpIntervalCalculator` (bandwidth-based interval) |
| `buffer` | Jitter buffer: `JitterBuffer` (adaptive playout delay, reordering, duplicate/late/overflow handling) |
| `transport` | UDP transport: `RtpTransport` (paired ports), `RtpSender` (encode + send), `RtpReceiver` (virtual-thread receive loop) |

## RTP-Specific Coding Conventions

### Packet Types
- **RTP** (RFC 3550 Section 5): version=2, padding, extension, CC, marker, PT, seq, timestamp, SSRC, CSRC list, header extension
- **RTCP** (RFC 3550 Section 6): SR (200), RR (201), SDES (202), BYE (203), APP (204)
- Compound packets must start with SR or RR, followed by SDES (with CNAME)

### SSRC and Collision Detection
- SSRC generated via `SecureRandom` (32-bit unsigned)
- Collision detection checks incoming SSRC against local SSRC
- Resolution (RFC 3550 8.2) replaces the local participant with a new non-colliding SSRC, preserving the CNAME, and updates `localSsrc` — receivers keep observing under the old SSRC, which is why per-SSRC state must be isolated (below)

### RTCP Interval Calculation (RFC 3550 Section 6.3)
- 5% of session bandwidth allocated to RTCP
- 25% of RTCP bandwidth to senders (if senders <= 25% of members)
- Minimum interval: 5 seconds (2.5 for initial)
- Randomization: 0.5 to 1.5 times deterministic interval
- Compensation factor: e/(e-1) = 1.21828
- Average packet size tracked via EWMA (1/16 weight)

### Jitter Buffer
- **ONE buffer per synchronization source** — `RtpReceiver` builds a buffer per arriving SSRC from a constructor template. Reordering, duplicate/late and jitter are per-source state (RFC 3550 3.6, 6.4.2): a single shared buffer lets a stray foreign-SSRC datagram on a shared port corrupt the intended stream's sequence space. Never "simplify" this back to one buffer.
- Fixed-capacity circular buffer (`RtpPacket[]` + parallel `int[]` sequence array) with wrap-around-aware duplicate/late checks (`seqCompare`: `(a - b) & 0xFFFF` < 0x8000)
- `ReentrantLock` for thread safety (concurrent producer, single consumer)
- Insert results: ACCEPTED, DUPLICATE, LATE
- **A.8 interarrival jitter** (the RR jitter field's source): EWMA (alpha = 1/16) of `|Δarrival − Δtimestamp|` in media-clock ticks. The arrival instant is converted from nanoseconds with the buffer's `clockRateHz` (the media clock from the SDP rtpmap) via a package-private `LongSupplier` clock seam (pinned by exact-value unit tests); without a clock rate the estimate stays 0. Updated only for ACCEPTED packets (a duplicate is a retransmission, not a new sample). The playout-delay EWMA (`adaptDelay`) is a SEPARATE mechanism — do not conflate the two in docs or compliance claims.
- Default: capacity=500, min delay=20ms, max delay=200ms

### Transport
- Even RTP port + odd RTCP port (RTP + 1) per RFC 3550 Section 11
- Blocking `DatagramChannel` for both channels (never reconfigured non-blocking) — the receive loop parks blocking I/O on a virtual thread
- **Bound with `SO_REUSEADDR`**: a host-side port forwarder (e.g. Colima's grpc forwarder) holds a `127.0.0.1:<port>` relay socket for container→host flows; without the flag the wildcard bind is EADDRINUSE on such a host and the receiver cannot start
- `RtpCodec.encode` allocates a fresh buffer per call and returns it to the caller — a shared pool would let concurrent encoders overwrite in-flight bytes
- Maximum UDP datagram size: 1500 bytes
- `RtpReceiver` runs on a virtual thread via `Thread.ofVirtual()`

### Unsigned Integer Handling
- All 32-bit fields (SSRC, timestamp, packet counts) stored as `long` masked with `0xFFFFFFFFL`
- Sequence numbers stored as `int` masked with `0xFFFF`
- NTP timestamp stored as 64-bit `long`

## Testing Practices

- **Golden vectors pin the WIRE bytes** (byte-exact `containsExactly` assertions in `RtpCodecTest`/`RtcpCodecTest`, hand-derived from the RFC field layouts) — round-trip tests are not proof; add a golden vector for any new wire-format branch
- Codec round-trip tests: encode -> decode for RTP and all RTCP packet types
- Jitter buffer tests: insertion, duplicate detection, late packet handling, overflow, adaptive delay, sequence wrap-around, and the A.8 estimate pinned with the explicit clock seam (exact expected values, no sleeps)
- Session tests: participant management, SSRC collision detection/resolution (asserts the local SSRC actually changes and the participant is replaced), sender counting
- RTCP interval calculator tests: deterministic and randomized interval computation, EWMA update
- Participant tests: send/receive statistics tracking, jitter update
- Transport tests: bind, send/receive, close lifecycle, coexistence with a loopback-alias socket
- Receiver E2E (loopback UDP): decode path, per-source isolation, duplicate-not-delivered, garbage tolerance
- Live reference: the `interop-infra` group's `ffmpeg-rtp` service streams real H.264 RTP at the host — the interop asserts the wire contract (see [root AGENTS.md](../../AGENTS.md) verification protocol; run book in `interop-tests/doc/plans/WIP.md`)
