# snmp — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches kept (WIP D-22) — the socket branch is
sustained >10% better in every run of every metric (300 single-OID GETs
+ 100 GETBULK walks per run); the service branch
(`SnmpAgentService`/`SnmpManagerService`) remains the unified default.

## Entry Points

| Class | Role |
|-------|------|
| `SnmpAgent` | `new SnmpAgent(mib, usmEngine)` (default UDP/161) + `start()`; `sendTrapV2`, `sendInform` |
| `MibTree` | OID → `SnmpValue` tree; `get`/`getNext`/`getCeiling` power GET/GETNEXT/GETBULK |
| `SnmpManager` | `get(ObjectIdentifier...)`, `getBulk(nonRepeaters, maxReps, …)`, `set(VarBind…)`; community ctor for v1/v2c, `UsmEngine` ctor for v3 |
| `UsmEngine` / `UsmUser` / `VacmAccessControl` | SNMPv3 USM security + VACM access model |
| `SnmpCodec` | BER wire format (built on network/common) |

## Scenarios

### Agent + community-based manager

```java
var mib = new MibTree();
mib.put("1.3.6.1.2.1.1.6.0", SnmpValue.OctetString.of("lego-flow"));
var agent = new SnmpAgent(mib, new UsmEngine(new byte[] {1, 2, 3}));
agent.start();

var manager = new SnmpManager("127.0.0.1", agent.localPort(), "public");
var response = manager.get(ObjectIdentifier.parse("1.3.6.1.2.1.1.6.0"));
```

### SNMPv3 with auth/priv

Construct the `SnmpManager` with a `UsmEngine` holding a `UsmUser`
(auth + priv protocol); the agent enforces the user through
`VacmAccessControl` — `SecurityLevel` selects noAuthNoPriv /
authNoPriv / authPriv per message.

## Demos

In the `demos` module (`ssg.legoflow.network.snmp.demo`): `DemoSnmpAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
