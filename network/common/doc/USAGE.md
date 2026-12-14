# common — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — no transport branch of its own. The
ASN.1/BER/DER types and the OID registry are consumed by the protocol
modules (ldap, snmp, …) that own the session, not by one.

## Entry Points

| Class | Role |
|-------|------|
| `BerEncoder` / `BerDecoder` | BER TLV encode/decode (tag + length + content) |
| `Asn1Type` (sealed) | `Asn1Sequence`, `Asn1Set`, `Asn1OctetString`, `Asn1ObjectIdentifier`, strings, `Asn1Null`, … |
| `BerTag` / `BerLength` / `BerUtils` | Tag arithmetic and long-form length framing |
| `DerEncoder` | DER (canonical BER) variant |
| `ObjectIdentifier` | `parse("1.3.6.1.…")`, `of(int… arcs)`, `child`, `startsWith`, `toDottedString` |
| `OidRegistry` / `StandardOids` | Well-known OID lookup |

## Scenarios

### OID handling

```java
var sysUpTime = ObjectIdentifier.parse("1.3.6.1.2.1.1.3.0");
var isMib2 = sysUpTime.startsWith(ObjectIdentifier.parse("1.3.6.1.2.1"));
```

### BER round trip

Encode an `Asn1Type` tree with `BerEncoder`, decode it back with
`BerDecoder` — the same pair the snmp `SnmpCodec` and ldap codec build
on, so a value encoded by a protocol module decodes through this
library unchanged.

## Demos

In the `demos` module (`ssg.legoflow.network.common.demo`):
`DemoNetworkCommonAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
