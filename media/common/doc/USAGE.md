# media/common — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — the SDP model and payload
registry the media protocols (rtsp, sip, rtp) serialize and parse;
it owns no transport.

## Entry Points

| Class | Role |
|-------|------|
| `SessionDescription` / `MediaDescription` | RFC 4566 session + media blocks |
| `SdpWriter` (codec package) | `SdpWriter.write(SessionDescription) → String` — CRLF SDP serialization (the rtsp DESCRIBE body) |
| `SessionBuilder` / `MediaBuilder` | The documented construction path: `origin`, `sessionName`, `media(…)`; `MediaBuilder` auto-adds `a=rtpmap` for typed `RtpMap`s |
| SDP field types | `Attribute`, `ConnectionInfo`, `Direction`, `Timing`, `RtpMap`, `Fingerprint`, `IceCandidate`, `Bandwidth`, `RepeatTime`, `FormatParameters` |
| `PayloadRegistry` / `PayloadType` | Well-known payload types ↔ clock-rate mappings |

## Scenarios

### Build and serialize a session

```java
var media = new MediaBuilder(MediaType.VIDEO, 0, TransportProtocol.RTP_AVP)
        .format(96)
        .connectionInfo(ConnectionInfo.unicast("IN", "IP4", "0.0.0.0"))
        .direction(Direction.SENDONLY)
        .rtpMap(RtpMap.of(96, "DEMO", 90000))
        .build();
var session = new SessionBuilder()
        .origin("-", 12345L, 1L, "IN", "IP4", "127.0.0.1")
        .sessionName("Demo Stream")
        .media(media)
        .build();
String sdp = SdpWriter.write(session);
```

Prefer the builders over the raw `MediaDescription` ctor: the builder
emits `a=rtpmap` from the typed `RtpMap`, which the raw ctor does not.

## Demos

In the `demos` module (`ssg.legoflow.media.common.demo`):
`DemoSdpAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
