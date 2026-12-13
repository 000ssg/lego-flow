# postgresql — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-26) — OLTP-polling
workload on the instrumentation-stripped build; the socket branch is
sustained >10% better in every run of every metric. The service branch
(`PgClientService`/`PgServerService`) remains the unified default; the
static `PgClient.connect(host, port, …)` factory is the socket entry.

## Entry Points

| Class | Role |
|-------|------|
| `PgClient` | `PgClient.connect(host, port, database, username, password)` (socket) or `new PgClient(connection, transport)` (injected); `execute(sql)`, `PgStatement`, `PgCopyStream` |
| `PgServer` | `new PgServer([authenticator])` + `start(port)`; `CopyHandler`, `NotificationManager`, `PgServerService` |
| `InMemoryDatabase` | SQL store: `execute(sql, params…) → ResultSet` |
| Auth | `PgAuthenticator`: cleartext, MD5, SCRAM-SHA-256 |
| `PgCodec` + wire messages | Full v3 protocol (Startup, Query, Parse/Bind/Execute, Copy, Notify) |

## Scenarios

### Run SQL against an in-memory server

```java
var server = new PgServer();
server.start(port);
var client = PgClient.connect("127.0.0.1", port, "test", "postgres", "");
int rows = client.execute("CREATE TABLE t (id INT)");
client.execute("INSERT INTO t VALUES (1)");
```

### COPY and NOTIFY

`PgCopyStream` pipes a COPY IN/OUT data phase; the server's
`NotificationManager` delivers `LISTEN`/`NOTIFY` async messages to
listening sessions.

## Demos

In the `demos` module (`ssg.legoflow.database.postgresql.demo`):
`PostgreSqlDemo`, `DemoPostgreSqlAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
