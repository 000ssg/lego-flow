# RTP — Reference Specifications (local copies)

Offline copies of the specifications this module implements, with the
source URLs. Verify a formula or wire layout against these before
changing code (Protocol Fix Discipline: evidence gate).

| File | Specification | Source |
|------|--------------|--------|
| `rfc3550.txt` | RFC 3550 — RTP: A Transport Protocol for Real-Time Applications (July 2003) | <https://www.rfc-editor.org/rfc/rfc3550.txt> |
| `rfc3551.txt` | RFC 3551 — RTP Payload Formats (July 2003) | <https://www.rfc-editor.org/rfc/rfc3551.txt> |
| `rfc6184.txt` | RFC 6184 — RTP Payload Format: H.264 Video (April 2011) | <https://www.rfc-editor.org/rfc/rfc6184.txt> |

## Frozen wire facts

Field layouts are normative in the RFCs (RFC 3550 §5.1/§5.3.1/§6.1/§6.4.1/
§6.4.2/§6.5/§6.6); the codec pins them with golden vectors (byte-exact
assertions in `RtpCodecTest` / `RtcpCodecTest`) because round-trip tests
are not proof.

Reference-implementation observations (ffmpeg 9.1, `jrottenberg/ffmpeg`,
verified live against the `ffmpeg-rtp` interop fixture —
`interop-tests/docker-compose.infra.yml`):

- The unicast `rtp` muxer (`-f rtp udp://...`) sends **RTP only** — no
  RTCP at all, not even a BYE with `-rtpflags send_bye` (checked on the
  RTCP port over 11 s plus a clean exit). The RTCP codec is therefore
  pinned by golden vectors, not by a live exchange.
- H.264 output negotiates `a=rtpmap:96 H264/90000` (payload type 96,
  90 kHz media clock, `packetization-mode=1`), 3600 ticks per frame at
  25 fps.
- Marker semantics: the marker bit is set on the **last** packet of each
  media frame; a split frame (e.g. an IDR: one STAP-A SPS/PPS packet +
  several FU-A fragments, all sharing the frame's timestamp) carries the
  marker on its final fragment only.
- Small frames are bundled into a single STAP-A packet (the first payload
  byte is NAL type 24); frame starts otherwise carry NAL types
  1/5/7/8, or 24/25 (STAP-A/B) or 28 (FU-A) per RFC 6184.
- The rtp INPUT protocol (receiving side) auto-detects payload type 0 as
  PCMU 8 kHz and sends no RTCP RR.
