# rtsp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches — the service classes
(`RtspClientService`/`RtspServerService`) are the unified default; the
direct socket entries (`RtspServer(port)`, in-process
`RtspClient(uri, server)`) remain for tests and demos.

## Entry Points

| Class | Role |
|-------|------|
| `RtspServer` | `new RtspServer(port)`, AutoCloseable; `RtspHandler` + `MediaSource` supply the session; `StreamController`/`RtspSession` manage play state |
| `RtspClient` | `describe()` → SDP body, `setup(transportHeader) → SetupResult`, `play([range])`, `pause()`, `teardown()` |
| `RtspMethod` / `RtspRequest` / `RtspResponse` / `RtspStatus` | RFC 2326 method/status model |
| `RangeHeader` / `TransportHeader` | `npt=`/`clock=` ranges; the SETUP transport parameter |
| `InterleavedFrame` / `InterleavedFrameCodec` / `InterleavedTransport` | `$`-framed RTP-over-TCP interleaving |
| Service layer | `RtspClientService`/`RtspServerService` + channel handlers |

## Scenarios

### Describe and set up a stream

```java
var server = new RtspServer(port);
var client = new RtspClient("rtsp://127.0.0.1:" + port + "/stream", server);

RtspResponse describe = client.describe();      // body is RFC 4566 SDP (SdpWriter)
SetupResult setup = client.setup(
        "RTP/AVP;unicast;client_port=" + rtpPort + "-" + (rtpPort + 1));
boolean hasTransport = setup.transport() != null;
client.play();
```

### Paused playback with a clock range

`client.play("npt=5-")` resumes at the session clock position;
`pause()` keeps the session alive — the sequence counters in the RTP
payload must continue, not restart.

## Demos

In the `demos` module (`ssg.legoflow.media.rtsp.demo`):
`StreamingServerDemo`, `ClientPlaybackDemo`, `DemoRtspAll` — and the
composite `demos.media.RtspRtpMediaDemo` (RTSP control + real RTP
media in one JVM).

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
