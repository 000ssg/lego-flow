# wamp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — the router is message-driven over an
injected `WampTransport`; serializers (JSON / MessagePack / CBOR) are
pluggable via `WampSerializerFactory`; the websocket demos show the
over-WebSocket variant.

## Entry Points

| Class | Role |
|-------|------|
| `WampRouter` | `route(WampMessage, WampTransport[, sessionId])` — dispatches REGISTER/CALL/PUBLISH/… between sessions; meta procedures (`wamp.session.*`) |
| `WampSession` | Per-connection state: `establish(sessionId, realm)`, subscriptions/registrations, auth id |
| `Caller` / `Callee` / `Subscriber` / `Publisher` | The WAMP roles — `Caller.call(procedure, args)` returns `CompletableFuture<WampMessage.Result>`; `Callee.register(procedure, handler)` + `handleInvocation` |
| `WampMessage` | Sealed message records (Challenge, Authenticate, Register, Call, Result, …) |
| `WampSerializerFactory` | `createJson()`, `createMessagePack()`, `createCbor()`; `supportedSubprotocols()` = 3 |
| `WampCraAuth` | WAMP-CRA: `generateChallenge`, `sign`, `verify` (HMAC-SHA256, Base64) |

## Scenarios

### RPC: caller + callee around a router

```java
var callee = new Callee(serverTransport);
callee.register("time.now", args -> List.of(Instant.now().toString()));

var caller = new Caller(clientTransport);
var result = caller.call("time.now", List.of()).get(5, TimeUnit.SECONDS);
```

The router routes the `WampMessage.Register`/`WampMessage.Call` traffic
between the two transports; `Callee.handleInvocation` runs the handler and
answers with a `WampMessage.Result` that `Caller.handleResult` completes.

### WAMP-CRA authentication + binary subprotocol

The session receives a `WampMessage.Challenge` ("wampcra" + a JSON
challenge string), signs it with `WampCraAuth.sign(challenge, secret)`,
and responds with `WampMessage.Authenticate` — round-tripped through the
CBOR or MessagePack serializer (the `WampAdvancedDemo` below pins this).

## Demos

In the `demos` module (`ssg.legoflow.wamp.demo`): base — `SimpleRpcDemo`,
`SimplePubSubDemo`, `ChatRoomDemo`, `CalculatorServiceDemo`,
`MultiRealmDemo`, `WampAdvancedDemo` (CRA + binary serializers);
websocket — `FullWampServerDemo`, `WsRpcDemo`, `WsPubSubDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
