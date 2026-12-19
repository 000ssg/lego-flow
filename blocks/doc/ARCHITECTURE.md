# Blocks Module — Architecture

## Module Purpose

The blocks module provides the foundational data processing abstractions for the entire Lego Flow framework. All higher-level modules (service, http, websocket, wamp) build on these primitives.

## Key Abstractions

### DataProcessor<I,O> (DP)
Bidirectional data processing unit with two type parameters:
- **I** — remote/external type (consumed from and produced to the outside)
- **O** — local/internal type (accepted and submitted internally)

### Data Flow

```mermaid
graph LR
    subgraph "consume (Remote → Local)"
        I1["I (Remote)"] --> DF_I1["DF&lt;I&gt;"] --> Conv1["convert(I→O)"] --> DF_O1["DF&lt;O&gt;"] --> Accept["accept(O)"]
    end

    subgraph "submit (Local → Remote)"
        Submit["submit(O)"] --> DF_O2["DF&lt;O&gt;"] --> Conv2["convert(O→I)"] --> DF_I2["DF&lt;I&gt;"] --> I2["I (Remote)"]
    end
```

Filter application order (matches `AbstractDataProcessor`):
- **`consume()`**: inputFilters → convertToOutput → outputFilters → accept
- **`consumeSingle()`** — one-item form: the base class builds the single-element array once and runs the identical pipeline (opt_2 P1-6); interface default delegates to `consume()`
- **`submit()`**: outputFilters → convertToInput → inputFilters → produce
- **`submitSingle()`** — one-item form of `submit()` (opt_2 P1-6)

A filter MAY return the input array unchanged (pass-through) — the pipeline reuses the array reference without copying; an empty filter list skips the stage entirely (no iteration).

### DataFilter<T> (DF)
Positioned at type boundaries:
- **DF<I>** — at remote boundary (consume entry, produce exit)
- **DF<O>** — at local boundary (after I→O conversion, before O→I conversion)

Filters are chained (SequencedCollection). Each filter can transform, validate, or reject data.

## Design Patterns

- **Template Method** — AbstractDataProcessor: subclasses implement convertToOutput/convertToInput; base wires filter chains and statistics
- **Observer** — StateListener for state transitions (AbstractDataProcessor only; AbstractDataFilter updates state but has no listener mechanism)
- **Chain of Responsibility** — filter chains

## State Machine

```mermaid
graph LR
    IDLE --> CONNECTING
    IDLE --> READY
    IDLE --> STOPPED
    CONNECTING --> READY
    CONNECTING --> FAILED
    CONNECTING --> STOPPED
    READY --> PAUSED
    READY --> FAILED
    READY --> STOPPED
    PAUSED --> READY
    PAUSED --> FAILED
    PAUSED --> STOPPED
    FAILED --> CONNECTING
    FAILED --> READY
    FAILED --> STOPPED
```

Valid transitions (from `ProcessorState.VALID_TRANSITIONS`):

| From       | To                              |
|------------|---------------------------------|
| IDLE       | CONNECTING, **READY**, STOPPED  |
| CONNECTING | READY, FAILED, STOPPED          |
| READY      | PAUSED, FAILED, STOPPED         |
| PAUSED     | READY, FAILED, STOPPED          |
| FAILED     | CONNECTING, READY, STOPPED      |
| STOPPED    | *(none — terminal)*             |

STOPPED is terminal — no transitions out.

## Thread Safety

- AtomicReference for state (both AbstractDataProcessor and AbstractDataFilter)
- Statistics: `ConcurrentHashMap` + `AtomicLong` full path, fronted by a per-direction fast pair (volatile holder) resolved at first use — the pair holds the SAME `AtomicLong` instances the maps hold, so fast and full paths write the same counters; a second type in a direction latches the clean fallback; `statisticsEnabled` flag (default on) gates the hot-path records (opt_2 P1-7)
- CopyOnWriteArrayList for filter chains (inputFilters, outputFilters) and StateListeners — in AbstractDataProcessor only; AbstractDataFilter uses no concurrent collections

## Extension Points

- Custom DataProcessor<I,O> implementations (extend AbstractDataProcessor)
- Custom DataFilter<T> implementations (extend AbstractDataFilter)
- Custom Context implementations (implement Context interface)

---

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md)
- [Root Architecture](../../doc/ARCHITECTURE.md) | [Root README](../../README.md)
