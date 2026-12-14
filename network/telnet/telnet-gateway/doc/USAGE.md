# telnet-gateway — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-24) — telnet is a stream
protocol, so the A/B workload is an ECHO round-trip stream; the socket
branch sustained >10% better in every run. The service branch
(`TelnetClientService`/`TelnetServerService`) remains the unified
default for integrated deployments.

## Entry Points

| Class | Role |
|-------|------|
| `TelnetClient` | `TelnetClient.builder().connect(host, port).negotiator(…).build()` + `start()`, `send`, `close` |
| `TelnetServer` | `TelnetServer.builder().port(…).onConnection(…).build()` + `start()`; `TelnetSession` per connection, `getPort()` |
| `TelnetGateway` | High-level bidirectional gateway; `GatewayListener` events (connected, negotiated, resized, tty, command) |
| Service layer | `TelnetClientService`/`TelnetServerService` + channel handlers |

## Scenarios

### Client to a gateway server

```java
var client = TelnetClient.builder()
        .connect("127.0.0.1", server.getPort())
        .negotiator(negotiator)
        .build();
client.start();
client.send("ls\n");
```

### Session events

Register a `TelnetGateway.GatewayListener` on the gateway — `NAWS`
re-sets the terminal size (`ResizeEvent`), TTYPE exchanges surface as
`TtyEvent`, and raw command traffic as `CommandEvent`, so a terminal
emulator drives the session purely from events.

## Demos

In the `demos` module (`ssg.legoflow.network.telnet.gateway.demo`):
`GatewayDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
