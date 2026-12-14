# media / rtsp — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `rtsp` module implements RTSP 2.0 (RFC 7826) from scratch. It provides protocol codec, server, client, and interleaved binary transport (RTP-over-TCP) for real-time media streaming control.

## Key Interfaces

- `RtspCodec` — dual-mode codec: static methods for one-shot encode/decode, instance methods for stream-oriented ByteBuffer accumulation
- `RtspServer` / `RtspHandler` — server with handler callback pattern; the DESCRIBE body is serialized RFC 4566 SDP via media-common's `SdpWriter` (the raw `MediaDescription` constructor does not emit `a=rtpmap` from a typed `rtpMaps` entry, so the wire attribute must be present in the description's attribute list — the documented `SessionBuilder`/`MediaBuilder` path adds it automatically)
- `RtspClient` / `RtspClientSession` — client with DESCRIBE/SETUP/PLAY/PAUSE/TEARDOWN
- `InterleavedFrameCodec` — binary frame codec for RTP-over-TCP ($ prefix)
- `StreamController` / `StreamState` — media stream lifecycle management

## Package Breakdown

| Package | Purpose |
|---------|---------|
| `protocol` | Codec, request/response records, headers, methods, status codes, transport/range headers |
| `server` | RTSP server, handler, session, stream controller, media source |
| `client` | RTSP client, session tracking, setup result |
| `interleaved` | RTP-over-TCP binary frame interleaving |
| `transport` | `RtspTransport` SPI, `InMemoryRtspTransport` for tests |

Demo applications (`DemoRtspAll`, `StreamingServerDemo`, `ClientPlaybackDemo`) live in the top-level `demos` module (`ssg.legoflow.media.rtsp.demo`), not in this module.

## Stream-Oriented RtspCodec

`RtspCodec` supports two usage modes:
- **Static methods** (`encodeRequest`, `decodeRequest`, etc.) — stateless, thread-safe, for complete messages
- **Instance methods** (`feedRequestData`, `feedResponseData`, `hasBufferedData`) — stateful stream-oriented decoding with internal `ByteBuffer` accumulator

The instance API handles TCP stream reassembly: partial messages are buffered internally, and complete messages are returned when enough data has arrived. Remainder bytes (from pipelined messages) are saved for subsequent calls. An instance is **not** thread-safe and should be owned by a single pipeline/connection.

This follows the same accumulator pattern as `Http2FrameCodec`, `SipCodec`, and `LdapCodec`. The transport layer (`ProcessingThread`) passes raw read chunks; the codec handles message boundary detection and reassembly.

## Testing Practices

- Protocol codec tests: encode/decode round-trips for requests and responses
- Header tests: case-insensitive lookup, multi-value, transport/range parsing
- Server tests: session management, stream controller state transitions
- Client tests: session tracking, setup results
- Interleaved tests: frame encode/decode, transport operations
- Demo functional tests (in the top-level `demos` module): `StreamingServerDemoTest`, `DemoRtspAllTest`
- Stream-oriented codec feed: `RtspCodecStreamTest` — TCP reassembly (partial headers, partial bodies, pipelined messages in one feed, buffered-data detection) and the decode error branches (invalid request line, empty/invalid status line, declared-but-absent body)
- Test count: 262 (22 files)

## Dependencies
- media-common (shared SDP parser)
- slf4j-api (logging)
