# stomp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `StompFrameCodec` reassembles frames over
an injected `ByteTransport` (bounded `receiveBy(deadline)` for handshakes,
unbounded `receive()` for session loops).

## Entry Points

| Class | Role |
|-------|------|
| `StompBroker` | Destination routing, subscriptions, transactions, ack modes, receipts, optional auth/ACL |
| `StompBrokerConfig` | Versions, heart-beats, authenticator, ACL checker, persistence, queue limits |
| `StompClient` | Connect, send, subscribe, ack/nack, transactions, receipts, heart-beats |
| `StompCodec` / `StompFrameCodec` | Frame parser/serializer with header escaping; stream reassembly |
| `StompFrame` | Immutable (command, headers, body) record |

## Scenarios

### Pub/sub with explicit acks

```java
var pair = InMemoryStompTransport.createPair();
var client = new StompClient(pair[1]);
client.connect("localhost");
client.subscribe("queue/tasks", "client",
        (frame) -> client.ack(frame.headers().get("message-id")));
client.send("queue/tasks", "work", "text/plain");
```

### Transactional send

Begin, send inside the transaction id, commit — the broker applies the
destination updates atomically at commit (see the module's transaction
E2E tests for the abort path).

## Demos

In the `demos` module (`ssg.legoflow.messaging.stomp.demo`):
`SimplePubSubDemo`, `RequestReplyDemo`, `TransactionalDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
