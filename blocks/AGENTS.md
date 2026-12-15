# blocks — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.


## Module Overview

The **blocks** module is the core data processing framework for Lego Flow. It defines the fundamental abstractions: `DataProcessor<I,O>` (DP), `DataFilter<T>` (DF), `Context`, `ProcessorState`, and `ProcessorStatistics`.

## Key Interfaces

### DP<I,O> — DataProcessor
- `consume(ctx, I...)` — receive I from remote → DF<I> → convert I→O → DF<O> → accept(O)
- `consumeSingle(ctx, I)` — one-item form; the base class builds the single-element array once and runs the same pipeline (opt_2 P1-6); default delegates to `consume`
- `produce(ctx, I...)` — send I remotely
- `accept(ctx, O...)` — locally receive O
- `submit(ctx, O...)` — locally submit O → DF<O> → convert O→I → DF<I> → produce(I)
- `submitSingle(ctx, O)` — one-item form of `submit` (opt_2 P1-6)

### DF<T> — DataFilter
- Positioned at boundaries: DF<I> wraps remote side, DF<O> wraps local side
- Can transform, validate, or reject data

### Context
- Provides logging (SLF4J), statistics, error handling, arbitrary attributes

### ProcessorState
- IDLE → CONNECTING → READY → PAUSED → FAILED → STOPPED

### ProcessorStatistics
- `recordIn`/`recordOut` — hot path: per-direction fast pair resolved once at first use (the same `AtomicLong` instances as the `ConcurrentHashMap`-backed full path — no merge on fallback); a second type in a direction latches the clean fallback; `setStatisticsEnabled(false)` switches the hot-path records off (default on, opt_2 P1-7); `recordInFull`/`recordOutFull` are the unconditional full path

## Testing

- **Framework**: JUnit 5 + AssertJ
- **103 tests passing** (10 files)

## Dependencies
- None (this is the base module)
