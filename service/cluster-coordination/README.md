
# Lego Flow Cluster Coordination — etcd/Raft

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-168-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.2.0-SNAPSHOT-blue.svg)]()

Distributed coordination primitives built on etcd and Raft consensus. Provides shared state management, leader election, distributed locking, leases, and key-value storage across cluster nodes.

## Overview

This module provides two layers of coordination:

1. **etcd Client API** — SPI-level client for the etcd primitive set (KV store, leases, watches, locks, elections, sessions, transactions) — an in-memory simulation, not an HTTP/gRPC wire client
2. **Raft Leader Election** — Lightweight Raft-style leader election simulation for in-process or in-cluster coordination

```
Application (leader election, config store, locks)
  -> etcd primitives (KV, leases, watches, locks, elections)
    -> in-memory simulation (ConcurrentHashMap store, completed futures)

  -> Raft Leader Election (term-based, CAS vote)
    -> RaftLogEntry (NORMAL, NOOP, CONFIG_CHANGE)
```

## Key Classes

- **EtcdClient** — Connection to the configured etcd endpoints (endpoint selection, state-change events)
- **EtcdKVStore** — Key-value operations (get, put, delete, range scan) over the in-memory store
- **EtcdLease** — TTL-based lease (grant, revoke, keep-alive)
- **EtcdLock** — Distributed mutex (lock()/unlock() over a leased CAS key)
- **EtcdElection** — Leader election (campaign, resign, leadership check)
- **EtcdSession** — Session bound to a lease (liveness tracking, scheduled keep-alive)
- **EtcdTransaction** — Compare-and-swap transactions (conditional put)
- **EtcdWatcher** — Key prefix watch (polls the store revision, emits events)
- **EtcdDiscovery** — `ClusterMembership` via etcd endpoint registrations
- **RaftLeaderElection** — Lightweight Raft leader election (term, CAS-implicit vote, log)
- **RaftLogEntry** — Raft log entry model (term, index, type, data)

## Quick Start

### Key-Value Store

```java
var config = EtcdConfig.builder()
    .endpoints(List.of(new InetSocketAddress("localhost", 2379)))
    .dialTimeout(Duration.ofSeconds(5))
    .build();

var client = new EtcdClient(config);
client.connect().join();
var store = new EtcdKVStore(client);

store.put("my-key", "my-value".getBytes(StandardCharsets.UTF_8)).join();
String value = store.getAsString("my-key").join();  // → "my-value"
```

### Leader Election

```java
var election = new EtcdElection(client, store, "my-service", "node-1");
election.campaign(30).join();  // Become leader (30 s lease TTL)

if (election.isLeader()) {
    // Perform leader-only work
}

election.resign().join();  // Step down
```

### Distributed Lock

```java
var lease = EtcdLease.grant(client, 30).join();
var lock = new EtcdLock(store, lease, "my-resource");
lock.lock().join();
try {
    // Critical section
} finally {
    lock.unlock().join();
}
```

### Watch for Changes

```java
var watcher = new EtcdWatcher(store, "/config/");
watcher.onEvent(event ->
    log.info("Config changed: {} → {}", event.key(), event.value()));
watcher.start();
```

## Primitive Coverage (etcd API mapping)

- **KV Store** — put, delete, prefix range with revision tracking
- **Leases** — Grant, revoke, keep-alive, TTL management
- **Locks** — Leased-CAS distributed mutex
- **Elections** — Campaign, resign, leadership observation
- **Sessions** — Lease-bound session with automatic renewal
- **Transactions** — Compare-and-swap with multi-op support
- **Watches** — Prefix watches with revision-ordered events

## Design Decisions

- **SPI-level simulation** — the etcd primitives (KV, leases, locks, watches) are in-memory simulations of the etcd API surface; a wire-backed implementation slots into the same class set
- **Separate Raft simulation** — `RaftLeaderElection` for environments without etcd (demos, testing, embedded)
- **Connection lifecycle** — `EtcdClient` selects the first reachable endpoint and fires state-change events (no auto-reconnect at SPI level)
- **Lease-based liveness** — Leases and sessions are the building blocks; locks and elections built on top
- **Async API** — All operations return `CompletableFuture` (synchronous ops wrapped in completed futures)
- **Simulation-first tests** — the suites run against the in-memory store (no real etcd server required)

## Dependencies

- **blocks** — core DP/DF data processing framework
- **service** — service lifecycle, scoped contexts
- **cluster-core** — membership SPI, `ClusterNode`, events

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
