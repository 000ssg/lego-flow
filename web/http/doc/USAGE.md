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
| `HttpServerHost` | The socket-bound server — puts any `HttpRequestHandler` on a real port (ephemeral with port 0; `getPort()` resolves after `start()`) |
| `HttpClient` / `HttpClientBuilder` | `send(host, port, request)` — a real TCP exchange (`sendAsync` for the CompletableFuture shape) |
| `SocketHttpTransport` | The wire `HttpTransport` — real socket I/O behind the client |
| `HttpProtocolCodec` | Request/response line, header, body parsing + serialization |
| `WebSocketFrameCodec` | Frames, masking, fragmentation, control messages |
| `HttpFeatureRegistry` / `HttpFeature` | Pluggable request/response pipeline stages (category-registered) |
| `HttpService` | The service-branch wiring on the channel manager |

## Scenarios

### A full exchange on a socket

```java
var router = new HttpRouter();
router.get("/ping", (ctx, req) -> HttpResponse.of(HttpStatus.OK, "pong"));
var host = HttpServerHost.of("127.0.0.1", 0, router);   // auth middleware composes here
host.start();

var client = new HttpClient(new ClientConfig(StandardProfiles.clientStandard()));
var response = client.send("127.0.0.1", host.getPort(),
        HttpRequest.of(HttpMethod.GET, "/ping"));        // real TCP exchange
```

The same `HttpRequestHandler` slot takes the http-auth add-on
(`AuthMiddleware`) or a router — the add-ons extend the core without
any core change. One request per connection (`Connection: close`);
the client's read timeout bounds the whole exchange.

### Feature pipeline customization

Register an `HttpFeature` (e.g. compression, auth, logging) in its
category — the registry orders features deterministically, so a custom
pipeline is a registry call, not a code fork.

## Demos

In the `demos` module (`ssg.legoflow.http.demo`): `DemoHttpAll`,
`multi/ClientServerPairDemo`, `multi/MultiServerDemo`,
`multi/LoadBalancedDemo`, `multi/AuthenticatedClientServerDemo`
(client + Basic-authed server + forward proxy, all on real sockets).

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
