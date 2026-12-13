# service — Usage

> Tier model: [root doc/USAGE.md](../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../AGENTS.md)

`service` is the bridge between Tier 1 (DP/DF) and Tier 2 (protocols on
sockets): `Service<I,O>` extends `DataProcessor<I,O>` with a connection
lifecycle, and the channel manager is the **only** component that owns
socket channels — always non-blocking.

## Entry Points

| Class | Role |
|-------|------|
| `Service<I,O>` | DP/DF + lifecycle (connect/close/disconnect), descriptor, dependencies, priority; `async()` returns the `AsyncService` wrapper |
| `AsyncService<I,O>` | Lightweight wrapper — `CompletableFuture<T>` results, sync implementation on virtual threads (sync-primary by design) |
| `ServiceContext` | `Context` + scoped sub-elements (Site/Application/Session/Request), user identity, role-based access control |
| `ServiceBuilder` / `ServiceComposer` | Functional construction: `onConvertToOutput(...)` lambdas, descriptors |
| `SelectableChannelManager` | The non-blocking selector loop; owns socket channels; never touched by protocol code |
| `PipelineByteTransport` | Production TCP `ByteTransport` — ring buffer inbound, one writer/one reader; owns no sockets |
| `InMemoryByteTransport` | Connected pair for tests without sockets |
| `UdpDataChannel` / `UdpChannelManager` / `MulticastDataChannel` | Datagram I/O, virtual-thread receive loops, multicast group management |
| `ServiceGroup` | Multi-selector I/O event loop (N+1 selectors, round-robin channel distribution) — the composite-protocol host |

## Scenarios

### A service defined with lambdas

```java
var svc = ServiceBuilder.<String, Integer>create("parser")
    .onConsume((ctx, data) -> Integer.parseInt(data))
    .onSubmit((ctx, num) -> String.valueOf(num))
    .build();
```

### A protocol over the manager (the canonical shape)

Protocol cores are transport-agnostic: they receive a `ByteTransport`
(`PipelineByteTransport` in production, `InMemoryByteTransport` in tests)
and the manager drives it. The protocol never opens a socket — this is the
rule the whole branch unification in [doc/plans/enforce_dpdf/PLAN.md](../../doc/plans/enforce_dpdf/PLAN.md)
enforces.

### Multi-protocol composition

Host several protocol services on one `ServiceGroup` (each group member a
selector-driven channel set) — the shape used by the UPnP composite demo
(see [demos README](../../demos/README.md)).

## Testing

L1–L4 layered model per [root doc/AGENTS_test_patterns.md](../../doc/AGENTS_test_patterns.md):
`InMemoryByteTransport` pairs for protocol logic, self-started servers on
loopback for E2E, `CountDownLatch` for synchronization.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md)
