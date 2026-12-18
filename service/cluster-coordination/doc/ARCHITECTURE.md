# Cluster Coordination (etcd/Raft) — Architecture

## Module Purpose

The cluster coordination module provides distributed coordination primitives built on etcd and Raft consensus. It enables shared state management, leader election, distributed locking, and key-value storage across cluster nodes — forming the coordination layer for cluster-aware applications.

## Architecture Overview

The module provides two layers of coordination:

1. **etcd Client API** — SPI-level client for the etcd primitive set (KV store, leases, watches, locks, elections, sessions, transactions) — an in-memory simulation, not an HTTP/gRPC wire client
2. **Raft Leader Election** — Lightweight Raft-style leader election simulation for in-process or in-cluster coordination

```mermaid
graph TD
    App["Application<br/>(leader election, config store, locks)"]
    subgraph "Coordination Layer"
        subgraph "etcd Integration"
            EC["EtcdClient<br/>(connection lifecycle)"]
            EK["EtcdKVStore<br/>(get, put, delete, range)"]
            EL["EtcdLease<br/>(grant, revoke, renew, TTL)"]
            ELK["EtcdLock<br/>(distributed mutex via leased CAS)"]
            EE["EtcdElection<br/>(campaign, resign, leadership)"]
            ES["EtcdSession<br/>(lease-tied session)"]
            ET["EtcdTransaction<br/>(compare-and-swap)"]
            EW["EtcdWatcher<br/>(prefix watches, event stream)"]
            ED["EtcdDiscovery<br/>(member list, peer discovery)"]
        end
        subgraph "Raft"
            RLE["RaftLeaderElection<br/>(term, CAS vote, log)"]
            RLEntry["RaftLogEntry<br/>(entry types: NORMAL, NOOP, CONFIG_CHANGE)"]
        end
    end
    App --> EC --> EK
    App --> EC --> EL
    App --> EC --> ELK
    App --> EC --> EE
    App --> EC --> ES
    App --> EC --> ET
    App --> EC --> EW
    App --> EC --> ED
    App --> RLE --> RLEntry
```

## Package Structure

```
ssg.legoflow.service.cluster.coordination/
  EtcdClient           — Connection to etcd cluster (endpoint selection, state-change events)
  EtcdConfig           — Connection configuration (endpoints, dial/request timeouts, auth)
  EtcdKVStore          — Key-value operations (get, put, delete, range scan)
  EtcdLease            — TTL-based lease (grant, revoke, keep-alive)
  EtcdLock             — Distributed mutex (lock/unlock via leased CAS)
  EtcdElection         — Leader election (campaign, resign, leadership check)
  EtcdSession          — Session bound to a lease (liveness tracking)
  EtcdTransaction      — Compare-and-swap transactions (conditional put)
  EtcdWatcher          — Key prefix watch (polled revision scan, event stream)
  EtcdDiscovery        — Cluster member discovery via etcd endpoints API
  raft/
    RaftLeaderElection — Lightweight Raft leader election (term, CAS vote, log)
    RaftLogEntry       — Raft log entry model (term, index, type, data)
```

## Design Decisions

- **SPI-level simulation** — the etcd primitives (KV, leases, locks, watches) are in-memory simulations of the etcd API surface; a wire-backed implementation slots into the same class set.
- **Separate Raft simulation** — `RaftLeaderElection` provides a lightweight, dependency-free leader election for environments without etcd (it delegates to `EtcdElection`). Useful for demos, testing, and embedded scenarios.
- **Connection lifecycle management** — `EtcdClient` selects the first reachable endpoint and fires state-change events; no auto-reconnect at SPI level.
- **Lease-based liveness** — Leases and sessions are the building blocks for distributed coordination; locks and elections are implemented on top of leases.
- **Async API** — All etcd operations return `CompletableFuture` for non-blocking execution.
