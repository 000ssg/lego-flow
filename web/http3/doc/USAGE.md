# web/http3 — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — QUIC over UDP datagrams on the
datagram channel; `QuicTlsEngine` (TLS 1.3 integration),
`QuicStreamManager`, `QuicFlowControl` back the HTTP/3 `Http3Feature`
pipeline on top of the web/http core.

## Entry Points

| Class | Role |
|-------|------|
| `QuicTlsEngine` | TLS 1.3 crypto: 1-RTT / 0-RTT handshake, key schedules |
| `QuicStreamManager` | Unidirectional/bidirectional streams over QUIC packets |
| `QuicFlowControl` | Per-stream + connection flow control, loss detection, congestion control |
| `Http3Feature` | The HTTP/3 protocol feature on the web/http pipeline |
| `HttpRouter` (from web/http) | Shared routing for HTTP/3 requests |

## Scenarios

### A connection with 0-RTT resumption

First connection completes the 1-RTT handshake and saves the
resumption state; the second connection presents it and sends 0-RTT
data in the first flight (`ZeroRttDemo` pins the state save/restore
boundary).

### Connection migration

The peer address changes (new NAT mapping) — the connection id keeps the
session alive while the transport migrates (`ConnectionMigrationDemo`).

## Demos

In the `demos` module (`ssg.legoflow.http3.demo`): `SimpleHttp3Server`,
`MultiplexingDemo`, `ZeroRttDemo`, `ConnectionMigrationDemo`,
`ServerPushDemo`, `DemoHttp3All`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
