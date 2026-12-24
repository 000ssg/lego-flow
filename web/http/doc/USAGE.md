# web/http — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches, one core — `HttpExchangeCore` holds
the branch-neutral exchange logic, and the socket branch
(`HttpServerHost` / `HttpClient` / `SocketHttpTransport`) and the
service branch (`HttpServerService` / `HttpClientService` /
`PipelineHttpTransport` on the channel manager) differ only in the byte
source/sink they feed it. The protocol core is the codec + request/
response exchange driven over the injected transport
(`HttpProtocolCodec`), plus the `WebSocketFrameCodec` for the WebSocket
upgrade path.

## Entry Points

| Class | Role |
|-------|------|
| `HttpServer` | `handleRequest(ctx, request)` — method/path dispatch, the `HttpFeature` extension points |
| `HttpServerHost` | The socket-bound server — puts any `HttpRequestHandler` on a real port (ephemeral with port 0; `getPort()` resolves after `start()`) |
| `HttpClient` / `HttpClientBuilder` | `send(host, port, request)` — a real TCP exchange (`sendAsync` for the CompletableFuture shape) |
| `HttpServerService` | The service-bound server — any `HttpRequestHandler` on the channel manager's selector (ephemeral with port 0; `port()` resolves after `connect()`) |
| `HttpClientService` | `send(request)` — a per-exchange connection on the channel manager (the branch-neutral `HttpExchangeCore` exchange) |
| `SocketHttpTransport` | The socket-branch wire `HttpTransport` — real socket I/O behind `HttpClient` |
| `PipelineHttpTransport` | The service-branch wire `HttpTransport` — the channel manager's ring transport |
| `HttpExchangeCore` | The branch-neutral exchange logic both branches drive (`prepareRequest` / `readRequest` / `writeResponse` / `readResponse` / `serveExchange`) |
| `HttpProtocolCodec` | Request/response line, header, body parsing + serialization |
| `WebSocketFrameCodec` | Frames, masking, fragmentation, control messages |
| `HttpFeatureRegistry` / `HttpFeature` | Pluggable request/response pipeline stages (category-registered) |
| `HttpService` | The request-handling service abstraction (the `Service<I,O>` pattern) — a handler slot for `HttpServer`'s dispatch |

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

### The same exchange on the service branch

```java
var ctx = new DefaultServiceContext(ServiceUser.anonymous());
var manager = new SelectableChannelManager(ctx, 8192, 50);
ctx.setAttribute("channelManager", manager);   // the service branch needs a channel manager
manager.startEventLoop();

var router = new HttpRouter()
        .get("/ping", (c, r) -> HttpResponse.of(HttpStatus.OK, "pong"));
var server = HttpServerService.builder("127.0.0.1", 0, router::dispatch).build();
server.connect(ctx);

var client = HttpClientService.builder("127.0.0.1", server.port()).build();
client.connect(ctx);
var response = client.send(HttpRequest.of(HttpMethod.GET, "/ping"));
// ... client.disconnect(ctx); server.disconnect(ctx); manager.stopEventLoop();
```

The same handler slot, the same `HttpExchangeCore` exchange — the bytes
ride the channel manager's selector + `PipelineHttpTransport` ring
instead of a raw socket. The E2E/interop read budgets ride the 90 s
scale (the client must outlast the server's per-exchange worst case);
the defaults are 30 s.

### Feature pipeline customization

Register an `HttpFeature` (e.g. compression, auth, logging) in its
category — the registry orders features deterministically, so a custom
pipeline is a registry call, not a code fork.

## Demos

In the `demos` module (`ssg.legoflow.http.demo`): `DemoHttpAll`,
`multi/ClientServerPairDemo`, `multi/MultiServerDemo`,
`multi/LoadBalancedDemo`, `multi/AuthenticatedClientServerDemo`
(client + Basic-authed server + forward proxy, all on real sockets),
`ServiceBranchServerClientDemo` (the service client ↔ the service
server on the channel manager rig).

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
