# Cluster Coordination — Compliance Report

> **SPI-level simulation (Stub & Prototype Discipline)** — the etcd
> primitives of this module (KV, leases, locks, elections, sessions,
> transactions, watches, discovery) are **in-memory simulations** of the
> etcd v3 API surface: a `ConcurrentHashMap` store, fixed-rate polling
> watches, and a "connection" that records the first configured endpoint
> with no wire I/O. The wire-backed implementation slots into the same
> class set (module `AGENTS.md`, Design Decisions). The Raft primitive is
> a lightweight CAS-based election simulation plus a log-entry record
> model — it is NOT the Raft protocol (no raft messages, no log
> replication). The matrix marks each row accordingly; a bare "✅" is
> reserved for the real code of that row.

## Specifications Covered
- etcd v3 API — Key-value store, leases, locks, elections, watches, sessions (the API surface; in-memory at the SPI level)
- Raft Consensus (Ongar/O'HarRoger thesis) — lightweight leader-election simulation (no log replication)
- [CNCF] Coordination patterns — Leader election, distributed lock, service discovery (in-memory)

## Compliance Matrix

### etcd v3 API

| Feature | Requirement | Status | Verification |
|---------|------------|--------|-------------|
| KV Store | Get, put, delete, range scan | ⚠️ SPI simulation — in-memory `ConcurrentHashMap` store, not etcd wire I/O | `EtcdKVStore`; `EtcdKVStoreTest` |
| Leases | Grant, revoke, renew, TTL management | ⚠️ SPI simulation — in-memory lease state | `EtcdLease`; `EtcdLeaseTest` |
| Distributed Lock | Acquire, extend, release (revkey-based) | ⚠️ SPI simulation — CAS on the in-memory store | `EtcdLock`; `EtcdLockTest` |
| Leader Election | Campaign, resign, leadership check | ⚠️ SPI simulation — CAS on a leased key | `EtcdElection`; `EtcdElectionTest` |
| Sessions | Lease-bound session with liveness | ⚠️ SPI simulation — in-memory | `EtcdSession`; `EtcdSessionTest` |
| Transactions | Compare-and-swap (conditional put) | ⚠️ SPI simulation — in-memory CAS | `EtcdTransaction`; `EtcdTransactionTest` |
| Watches | Key prefix watch with event stream | ⚠️ SPI simulation — fixed-rate revision polling; NO reconnection handling | `EtcdWatcher`; `EtcdWatcherTest` |
| Discovery | Cluster member endpoint listing | ⚠️ SPI simulation — in-memory registration | `EtcdDiscovery`; `EtcdDiscoveryTest` |
| Connection | First-endpoint selection + state-change events | ⚠️ SPI simulation — the simulated connect never fails, so the first endpoint is always selected; no reachability probe, no wire session | `EtcdClient`; `EtcdClientIntegrationTest` (pins the lifecycle against the simulation) |
| Connection | Endpoint failover, reconnect | ❌ Not implemented — no auto-reconnect at the SPI level (module `AGENTS.md`: "no auto-reconnect at SPI level"); a dead connection is never redialed | — |
| Config | Endpoints, dial timeout, auth | ✅ Implemented (config record; its wire consumer does not exist yet — the values are carried, not exercised) | `EtcdConfig`; `EtcdConfigTest` |

### Raft Consensus (Leader Election)

| Requirement | Status | Verification |
|------------|--------|-------------|
| Term-based leader election | ⚠️ Simulation — term-based CAS election on a leased key (the vote is implicit; no Raft message protocol) — "useful for demos, testing, and embedded scenarios" (module `AGENTS.md`) | `RaftLeaderElection` with monotonic terms, one vote per term; `RaftLeaderElectionTest` |
| Log entries (record model only) | ✅ Implemented — the `RaftLogEntry` data model (NORMAL, NOOP, CONFIG_CHANGE) with monotonically non-decreasing terms; NO log replication exists | `RaftLogEntryTest` |

### Thread Safety

| Requirement | Status | Verification |
|------------|--------|-------------|
| Concurrent KV operations | ⚠️ Concurrent access to the in-memory `ConcurrentHashMap` store (no async HTTP client — the earlier claim was false; there is no wire path) | `EtcdKVStoreTest` |
| Lease renew safety | ⚠️ In-memory keep-alive with atomic state | `EtcdLeaseTest` |
| Concurrent lock attempts | ⚠️ CAS on the in-memory store (compare-and-create) | `EtcdLockTest` |
| Watch polling | ⚠️ Fixed-rate revision polling; concurrent poll safety only — NO reconnection (not implemented at the SPI level) | `EtcdWatcherTest` |
