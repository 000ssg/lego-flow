# cluster-discovery — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — mDNS-SD advertising/browsing over the
service-layer transport; no socket branch of its own.

## Entry Points

| Class | Role |
|-------|------|
| `MdnsResponder` | `new MdnsResponder(DnsSdServiceRecord[, interfaceAddr])` — answers PTR/SRV/TXT/A queries for one service |
| `MdnsQuerier` | Issues multicast mDNS queries on an interface |
| `DnsSdBrowser` | Service browsing (PTR + SRV/TXT resolution), refresh interval |
| `DnsSdDiscovery` | High-level discovery facade |
| `DnsSdServiceRecord` | The advertised service (type, instance, target, port, TXT, TTL) |
| `DnsSdRecordBuilder` | `buildPtr`/`buildSrv`/`buildA`/`buildTxt`/`buildResponse` |
| `MdnsPacketCodec` | RFC 6762 packet (de)serialization; `MdnsConflictResolver` for instance-name clashes |

## Scenarios

### Advertise and browse a service

```java
var record = new DnsSdServiceRecord("_http._tcp", "local.", "demo",
        "demo.local.", targetAddr, 8080, 0, 1,
        Map.of("path", "/"), Duration.ofSeconds(30));
var responder = new MdnsResponder(record);
var browser = new DnsSdBrowser("_http._tcp", "local.", ifaceAddr);
```

The responder answers the browser's PTR/SRV/TXT exchange; TXT
attributes (e.g. `path`) carry deployment metadata per the DNS-SD
convention.

## Demos

In the `demos` module (`ssg.legoflow.demos.cluster`):
`DnsSdDiscoveryDemo`, `AutoDiscoveringWebClusterDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
