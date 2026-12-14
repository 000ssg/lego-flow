# kafka — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `KafkaConnection` takes an injected
`ByteTransport` and never touches sockets; the full 37-type API is driven
through `KafkaCodec`.

## Entry Points

| Class | Role |
|-------|------|
| `KafkaBroker` | Single-node broker: topic management, partition logs, consumer-group coordination, transaction manager, SASL, replica manager |
| `KafkaProducer` | Partitioner, acks, retries, idempotent + transactional modes |
| `KafkaConsumer` | Group membership (join/sync/heartbeat/leave), assignment (range/sticky/cooperative), offset management, rebalance listener |
| `KafkaAdminClient` | Topic CRUD, metadata, API versions, group inspection, config describe/alter, record deletion |
| `KafkaConnection` / `KafkaCodec` | Frame-level connection with correlation IDs; binary codec for all 37 API types |

## Scenarios

### Producer → consumer round trip

```java
try (var broker = new KafkaBroker("localhost", 0)) {
    broker.start();
    // client.transport() is the injected ByteTransport the
    // producer/consumer speak the framed protocol over
    var producer = new KafkaProducer(transport, "demo-producer");
    var result = producer.send("demo-topic", key, value);
    var consumer = new KafkaConsumer(transport, "demo-consumer", "demo-group");
    List<ConsumerRecord> records = consumer.poll(5000);
}
```

### Consumer groups with rebalancing

The consumer is constructed with its group id; the broker runs the
join/sync/heartbeat group protocol and assigns partitions (range /
sticky / cooperative) — a rebalance listener receives the assignment
changes, where you persist offsets and re-attach per-partition state.

## Demos

- The `demos` messaging category covers cross-protocol messaging; the kafka
  module's own E2E suite exercises broker + producer + consumer + admin in
  one JVM over the injected transport.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
