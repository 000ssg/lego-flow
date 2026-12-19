
# service / cluster-coordination — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Purpose

The `cluster-coordination` module provides distributed coordination primitives built on etcd and Raft consensus. It enables shared state management, leader election, distributed locking, and key-value storage across cluster nodes.

## Key Interfaces

### EtcdClient
Connection to the configured etcd endpoints (selects the first reachable one, fires state-change events). The other primitives are separate classes constructed with the client/store — they are not accessed through the client.

### EtcdKVStore
Key-value operations: get, put, delete, range scan, over an in-memory `ConcurrentHashMap` store (SPI simulation). Tracks revisions for optimistic concurrency control.

### EtcdLease
TTL-based lease: grant, keep-alive, revoke. Leases are the foundation for distributed coordination — locks and elections are built on top of leases.

### EtcdLock
Distributed mutex over a leased CAS key: `lock()` / `unlock()`; extension rides the underlying `EtcdLease` keep-alive.

### EtcdElection
Leader election via CAS on leased keys. Supports campaign, resign, leadership observation. Implements `AutoCloseable`.

### EtcdWatcher
Polling-based watch (fixed-rate scan of the store revision). Supports prefix watches; no reconnection handling.

### EtcdDiscovery
`ClusterMembership` SPI via etcd registrations. Nodes register with leased keys; watches detect membership changes.

### RaftLeaderElection
Lightweight Raft leader election simulation. Term-based election via CAS on a leased key (the vote is implicit). Useful for demos, testing, and embedded scenarios without etcd.

### RaftLogEntry
Log entry record with term, index, and EntryType enum (NORMAL, NOOP, CONFIG_CHANGE).

## Design Decisions

- **SPI-level simulation** — the etcd primitives (KV, leases, locks, watches) are in-memory simulations of the etcd API surface; a wire-backed implementation slots into the same class set
- **Separate Raft simulation** — `RaftLeaderElection` for environments without etcd (demos, testing, embedded); it delegates to `EtcdElection`
- **Connection lifecycle** — `EtcdClient` selects the first reachable endpoint and fires state-change events (no auto-reconnect at SPI level)
- **Lease-based liveness** — Leases and sessions are the building blocks; locks and elections built on top
- **Async API** — All operations return `CompletableFuture` (synchronous ops wrapped in completed futures)
- **Leader.toString()** — Parsed via `parseLeader()` for observe() consistency

## Thread Safety

- EtcdKVStore is in-memory (`ConcurrentHashMap`); ops are synchronous wrapped in completed futures
- EtcdLease keep-alive with atomic state
- EtcdLock via leased CAS puts on the in-memory store
- EtcdWatcher is a fixed-rate revision poll (no reconnection)
- RaftLeaderElection uses volatile term/leader state + CompletableFuture methods

## Package Structure

```
ssg.legoflow.service.cluster.coordination/
  EtcdClient           — Connection to etcd cluster
  EtcdConfig           — Connection configuration (endpoints, dial/request timeouts, auth)
  EtcdKVStore          — Key-value operations
  EtcdLease            — TTL-based lease
  EtcdLock             — Distributed mutex
  EtcdElection         — Leader election
  EtcdSession          — Lease-bound session
  EtcdTransaction      — Compare-and-swap transactions
  EtcdWatcher          — Key prefix watch
  EtcdDiscovery        — ClusterMembership via etcd
  raft/
    RaftLeaderElection — Lightweight Raft leader election
    RaftLogEntry       — Log entry model
```

## Testing

- **Framework**: JUnit 5 + AssertJ + Mockito
- `EtcdClientIntegrationTest` — connection lifecycle against the in-memory simulation
- Raft tests validate election semantics without external dependencies
- In-memory store used for all suites (no real etcd required)

## Dependencies

- **blocks** — core DP/DF data processing framework
- **service** — service lifecycle, scoped contexts
- **cluster-core** — membership SPI, `ClusterNode`, events
