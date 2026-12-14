# nats — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — the server core is headless
(`NatsServer.handleConnection(ByteTransport)`); the client takes an
injected transport; `NatsCodec` covers all 12 protocol operations.

## Entry Points

| Class | Role |
|-------|------|
| `NatsServer` | Headless core: connections handed in via `handleConnection`, virtual threads, auth, routing, JetStream |
| `NatsClient` | Connect, pub/sub, request/reply, headers, auto-inbox management |
| `NatsCodec` | Text protocol: INFO, CONNECT, PUB, HPUB, SUB, UNSUB, MSG, HMSG, PING, PONG, +OK, -ERR |
| `SubjectMatcher` | `*` single-token and `>` multi-level wildcards |
| `MessageRouter` | Queue-group round-robin, echo suppression |

## Scenarios

### Pub/sub with wildcards

```java
var client = new NatsClient(); client.connect(transport);
client.subscribe("orders.>", (subject, payload) -> { ... });
client.publish("orders.europe", payload);
```

### Request/reply with auto-inboxes

`client.request(subject, data, timeout)` allocates an inbox, registers the
one-shot subscription, and blocks the (virtual) thread until the reply or
the timeout, returning the `NatsMessage`.

## Demos

In the `demos` module (`ssg.legoflow.messaging.nats.demo`): `PubSubDemo`,
`RequestReplyDemo`, `QueueGroupDemo`, `JetStreamDemo`, `NatsClusterBusDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
