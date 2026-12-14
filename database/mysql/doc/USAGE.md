# mysql — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-25) — OLTP-polling
workload; the socket branch is sustained >10% better in every run of
every metric. The service branch (`MysqlClientService`/
`MysqlServerService`) remains the unified default; the static
`MysqlClient.connect(host, port, …)` factory is the socket entry.

## Entry Points

| Class | Role |
|-------|------|
| `MysqlClient` | `MysqlClient.connect(host, port, username, password, database)` (socket) or `new MysqlClient(connection, transport)` (injected); `execute(sql)`, `MysqlStatement`/`MysqlPreparedStatement` |
| `MysqlServer` | `MysqlServer(host, port)` + `start()`; `QueryExecutor`, `ClientSession`, `MysqlServerService` |
| `InMemoryDatabase` | SQL store backing the server |
| Auth plugins | `MysqlNativePassword`, `CachingSha2Password` (+ auth-switch) |
| `MysqlCodec` + protocol packets | Full client/server protocol (handshake, COM_*, result sets) |

## Scenarios

### Run SQL against an in-memory server

```java
var server = new MysqlServer("127.0.0.1", port);
server.start();
var client = MysqlClient.connect("127.0.0.1", port, "root", "", "test");
long affected = client.execute("CREATE TABLE t (id INT)");
client.execute("INSERT INTO t VALUES (1)");
```

### Prepared statements

`client.prepare(sql)` returns a `MysqlPreparedStatement` — the
statement runs COM_STMT_PREPARE/EXECUTE with typed bind parameters,
which is the path the transaction E2E tests exercise.

## Demos

In the `demos` module (`ssg.legoflow.database.mysql.demo`):
`DemoMysqlAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
