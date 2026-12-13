# web/http — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `HttpService` runs on the channel
manager; the protocol core is a codec + request/response exchange driven
over the injected transport (`HttpProtocolCodec`), plus the
`WebSocketFrameCodec` for the WebSocket upgrade path.

## Entry Points

| Class | Role |
|-------|------|
| `HttpServer` | `handleRequest(ctx, request)` — method/path dispatch, the `HttpFeature` extension points |
| `HttpClient` / `HttpClientBuilder` | Request execution (`standard()` pipeline, custom feature sets) |
| `HttpProtocolCodec` | Request/response line, header, body parsing + serialization |
| `WebSocketFrameCodec` | Frames, masking, fragmentation, control messages |
| `HttpFeatureRegistry` / `HttpFeature` | Pluggable request/response pipeline stages (category-registered) |
| `HttpService` | The service-branch wiring on the channel manager |

## Scenarios

### A full exchange

```java
var server = new HttpServer("pair-server", serverConfig);
var response = server.handleRequest(ctx, request);
var client = HttpClientBuilder().standard().build();
```

### Feature pipeline customization

Register an `HttpFeature` (e.g. compression, auth, logging) in its
category — the registry orders features deterministically, so a custom
pipeline is a registry call, not a code fork.

## Demos

In the `demos` module (`ssg.legoflow.http.demo`): `DemoHttpAll`,
`multi/ClientServerPairDemo`, `multi/MultiServerDemo`,
`multi/LoadBalancedDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
