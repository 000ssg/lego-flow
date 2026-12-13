# web/http2 — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `Http2Connection` + `PipelineHttp2Transport`
over the channel manager; the HTTP/1.1 → h2c upgrade path is a
`HttpFeature`-style handler (`Http2UpgradeHandler`).

## Entry Points

| Class | Role |
|-------|------|
| `Http2Connection` | Connection state machine: settings, streams, flow control windows, GOAWAY |
| `Http2FrameCodec` | All 10 frame types (data round-trip tested) |
| `Http2UpgradeHandler` | h2c upgrade from an HTTP/1.1 request |
| `PipelineHttp2Transport` | The pipeline transport for the service branch |
| `HttpRouter` (from web/http) | Shared request routing for the upgraded/multiplexed streams |

## Scenarios

### Multiplexing several streams on one connection

Open one `Http2Connection`, issue N requests on distinct stream ids —
response frames interleave on the same transport and are demuxed by
stream id; per-stream and connection flow-control windows bound the
in-flight data (the `FlowControlDemo` walks the WINDOW_UPDATE path).

### h2c upgrade

Send an HTTP/1.1 request carrying `Upgrade: h2c` — the
`Http2UpgradeHandler` switches the transport to framed mode without a new
connection (see `H2cUpgradeDemo`).

## Demos

In the `demos` module (`ssg.legoflow.http2.demo`): `SimpleHttp2Server`,
`MultiplexingDemo`, `FlowControlDemo`, `ServerPushDemo`, `H2cUpgradeDemo`,
`DemoHttp2All`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
