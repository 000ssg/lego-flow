# redis — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-27) — OLTP-polling
workload; the socket branch is sustained >10% better in every run of
every metric. The service branch (`RedisClientService`/
`RedisServerService`) remains the unified default.

## Entry Points

| Class | Role |
|-------|------|
| `RedisClient` | `new RedisClient(host, port)` + `connect()`; typed helpers (`set`/`get`/…), `execute(String... args) → RespType` |
| `RedisServer` | `new RedisServer([password])` + `start(host, port)`; all data types, `PubSubManager`, `StreamStore`, `TransactionExecutor`, `KeyExpiration` |
| `RedisPipeline` | Batched round trips (one write, N replies) |
| `RedisSubscriber` | SUBSCRIBE/PSUBSCRIBE loop |
| `ClusterClient` / `HashSlot` | RESP3-cluster: slot→node mapping (`ClusterInfo`) |
| `CommandRegistry` / `CommandHandler` | Server-side command dispatch |
| `RedisCodec` | RESP2/RESP3 wire format |

## Scenarios

### Key-value round trip

```java
var server = new RedisServer();
server.start("127.0.0.1", port);
var client = new RedisClient("127.0.0.1", port);
client.connect();
client.set("greeting", "hi");
String value = client.get("greeting");
```

### Pub/sub and streams

`RedisSubscriber` loops SUBSCRIBE and hands each message to a
callback; the server's `StreamStore` backs XADD/XREAD/XRANGE for
the stream demo.

## Demos

In the `demos` module (`ssg.legoflow.database.redis.demo`):
`RedisCacheDemo`, `RedisPubSubDemo`, `RedisStreamDemo`, `DemoRedisAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
