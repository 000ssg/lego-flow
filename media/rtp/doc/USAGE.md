# rtp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: socket-only today — UDP media transport
(`RtpTransport`); there is no service branch, so the "both branches"
decisions do not apply to this leaf.

## Entry Points

| Class | Role |
|-------|------|
| `RtpTransport` | `bind(InetSocketAddress, evenPort)` — RTP on the bound port, RTCP on +1; `rtpPort()` |
| `RtpSender` | `new RtpSender(transport, session, peer)` — sequence/timestamp managed by the caller via `RtpPacket.of(…)` |
| `RtpReceiver` | `new RtpReceiver(transport, session, jitterBuffer)` + `start(Consumer<RtpPacket>)` — inserts into the buffer, notifies on ACCEPTED |
| `JitterBuffer` | Reordering buffer: `insert` → ACCEPTED/DUPLICATE/LATE (circular; keep the sequence continuous across pauses) |
| `RtpPacket` / `RtpHeader` / `HeaderExtension` | RFC 3550 packet model |
| RTCP | `SenderReport`, `ReceiverReport`, `SourceDescription` (SDES), `Goodbye`, `ApplicationDefined`, `CompoundPacket` |
| `RtpSession` / `RtpParticipant` / `RtcpIntervalCalculator` | CNAME/SSRC identity, RTCP timing |
| `InMemoryRtpTransport` / `RtpByteTransport` | Test transport + byte-transport adapter |

## Scenarios

### Send and receive a stream

```java
var transport = RtpTransport.bind(new InetSocketAddress("127.0.0.1", 0), evenPort);
var session = new RtpSession("demo");
var sender = new RtpSender(transport, session, peerAddress);
sender.send(RtpPacket.of(96, seq, timestamp, session.localSsrc(), payload));

var jitter = new JitterBuffer(500, 20, 200);
var receiver = new RtpReceiver(transport, session, jitter);
receiver.start(packet -> System.out.println(packet.payload().length));
```

The sequence number must stay continuous across a paused interval —
a restart collides with still-buffered packets and the buffer reports
DUPLICATE.

## Demos

In the `demos` module (`ssg.legoflow.media.rtp.demo`): `RtpUdpDemo`,
`DemoRtpAll` — and the composite `demos.media.RtspRtpMediaDemo`
drives real RTP under an RTSP control plane.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
