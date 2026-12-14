# syslog — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-15). The service branch
(`SyslogSenderService`/`SyslogCollectorService`) remains the unified
default; the socket branch stays for the raw UDP/TCP/TLS collectors and
senders.

## Entry Points

| Class | Role |
|-------|------|
| `SyslogSender` | Facade: `SyslogSender.udp(host[, port])`, `.tcp(host, port[, FramingMode])`, `.tls(host, port)`; `send(facility, severity, message[, structuredData…])` |
| `SyslogCollector` | Collector facade delegating to a transport |
| Transports | `UdpSender`/`UdpCollector`, `TcpSender`/`TcpCollector` (octet-count or non-transparent framing), `TlsSender`/`TlsCollector` |
| `SyslogMessage` | RFC 5424 record: facility, severity, timestamp, hostname, app/proc/msg ids, structured data, message |
| `SyslogCodec` / `StructuredData` | RFC 5424 serialize/parse |
| `Facility` / `Severity` | The 8 × 8 PRI decomposition |

## Scenarios

### UDP sender → collector

```java
var collector = new UdpCollector(port);
collector.start(msg -> System.out.println(msg.message()));

var sender = SyslogSender.udp("127.0.0.1", port);
sender.send(Facility.USER, Severity.INFO, "demo message");
```

### TLS with non-transparent framing

`SyslogSender.tls(host, port)` pairs with `TlsCollector`; TCP framing
(`FramingMode.OCTET_COUNT` vs non-transparent per RFC 6587) is chosen
at both ends.

## Demos

In the `demos` module (`ssg.legoflow.network.syslog.demo`):
`DemoSyslogAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
