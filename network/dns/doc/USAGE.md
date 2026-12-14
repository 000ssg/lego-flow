# dns — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-14) — the largest measured
delta of the enforce_dpdf effort (p99 0.21 ms vs 60.79 ms on the eval
workload): the socket branch is the RFC 1035 §4.1 transaction-ID-matched
bounded round trip for high-rate/low-latency resolution, the service
branch (`DnsClientService`/`DnsServerService`) remains the unified
default for integrated deployments.

## Entry Points

| Class | Role |
|-------|------|
| `DnsClient` | Query client: UDP transport, TC→TCP fallback |
| `DnsLookup` | Convenience: `resolve(hostname) → List<InetAddress>` |
| `DnsResolver` / `StubResolver` / `RecursiveResolver` | Resolution strategies; `DnsCache` memoizes answers |
| `DnsServer` / `DnsHandler` | Authoritative server; `AuthoritativeZone` / `ZoneFile` carry zone data |
| `DnsCodec` + `protocol` types | RFC 1035 wire format; `rdata` package holds the record types (A, AAAA, MX, SRV, TXT, DNSSEC …) |
| Transports | `UdpTransport`, `TcpTransport` (length-prefixed), `DohTransport` (DNS-over-HTTPS), `DotTransport` (DNS-over-TLS), plus pipeline/in-memory for service and tests |

## Scenarios

### Client-side lookup

```java
var lookup = new DnsLookup(new InetSocketAddress("127.0.0.1", port),
        Duration.ofSeconds(5));
List<InetAddress> addrs = lookup.resolve("example.com");
```

### Authoritative server

```java
var server = new DnsServer(new InetSocketAddress(0), handler); // handler answers from zones
server.start();
```

The `DnsHandler` answers queries; `AuthoritativeZone` and `ZoneFile`
supply zone data (including DNSSEC signing in `rdata/dnssec`).

## Demos

In the `demos` module (`ssg.legoflow.network.dns.demo`): `DnsServerDemo`,
`ZoneManagementDemo`, `DemoDnsAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
