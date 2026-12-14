# cluster-core — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — cluster topology, membership, and
health run in-process over a `ClusterTransport` SPI; no socket branch
of its own.

## Entry Points

| Class | Role |
|-------|------|
| `ClusterManager` | `new ClusterManager(localNode, config, transport, healthChecker)` + `start()`/`leave()`; drives membership and role changes |
| `ClusterNode` / `ClusterRole` | Node identity; `ClusterNode.fromAddress(addr, port, role)` |
| `ClusterConfig` | Cluster settings (heartbeat cadence, election policy) |
| `ClusterMembership` | Current member view |
| `ClusterHealthChecker` | Liveness probes behind the `ClusterTransport` |
| `ClusterEvent` / `ClusterEventListener` | Membership/role/status notifications |
| `ConsistentHashRing` / `ConsistentHasher` | Ketama-virtual-node key→node mapping (`MurmurHash3`) |

## Scenarios

### Join a cluster

```java
var local = ClusterNode.fromAddress(localAddr, 8080, role);
var manager = new ClusterManager(local, config, transport, healthChecker);
manager.start();   // joins, then reacts to ClusterEvents on the listener
```

### Route keys to owners

`ConsistentHashRing` maps keys to nodes with Ketama virtual nodes —
add/remove nodes only remaps the arcs that crossed them, which is what
keeps partition ownership stable under membership churn.

## Demos

In the `demos` module (`ssg.legoflow.demos.cluster`):
`ClusterSimulationDemo`, `DistributedLeaderElectionDemo`,
`PartitionToleranceDemo`, `ClusterDemoRunner`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
