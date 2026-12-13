# amqp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only (no direct sockets in `src/main`) — the
container/client take an injected `ByteTransport` (`PipelineTransport` for
TCP, `InMemoryTransport` pairs for tests).

## Entry Points

| Class | Role |
|-------|------|
| `AmqpContainer` | Server: connection handling, session management, link routing, SASL auth |
| `AmqpClient` | Client: connect, create session, attach sender/receiver links, send/receive |
| `AmqpSession` | Multiplexing with flow-control windows (incoming/outgoing) |
| `SenderLink` / `ReceiverLink` | Credit-based delivery with tracking; blocking/timed receive + message-handler callback |
| `InMemoryTransport` / `PipelineTransport` | `ByteTransport` implementations — tests vs TCP |

## Scenarios

### Publish/subscribe pair over the in-memory transport

```java
var pair = InMemoryTransport.createPair();
var container = new AmqpContainer();
container.handleConnection(pair[0]);                          // server side
var client = new AmqpClient(config);
client.connect(pair[1]);                                      // client side
var session = client.createSession();
var sender = client.createSender(session, "pub-link", "topic/news");
client.send(sender, AmqpMessage.of("News item"), true);
var delivery = receiverLink.receive(5, TimeUnit.SECONDS);     // credit-based
```

### Flow-controlled bulk transfer

Attach a `SenderLink`, watch the credit window, and send until credits are
exhausted — the receiver's flow control (incoming/outgoing windows on
`AmqpSession`) is what bounds the in-flight deliveries.

## Demos

In the `demos` module (`ssg.legoflow.messaging.amqp.demo`):
`PubSubDemo`, `RequestReplyDemo`, `SimpleSendReceiveDemo`, `TransactionDemo`
— and the cross-protocol composites (`MqttCoapBridgeDemo`, `RtspRtpMediaDemo`)
show the same compose-don't-wrap pattern with a second protocol.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
