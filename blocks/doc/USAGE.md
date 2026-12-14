# blocks — Usage

> Tier model: [root doc/USAGE.md](../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../AGENTS.md)

`blocks` is Tier 1 itself — every other module's DP/DF API builds on these
abstractions. It has no transport: pure in-JVM data flow.

## Entry Points

| Class | Role |
|-------|------|
| `DataProcessor<I,O>` | Bidirectional processor: `consume` (remote→local through `DF<I>` + I→O conversion + `DF<O>` + `accept`) and `submit` (local→remote through the reverse path) |
| `DataFilter<T>` | Positioned transform/validate/reject stage; input filters wrap the remote side, output filters the local side |
| `Context` / `DefaultContext` | Logging, statistics, error handling, attributes for one processing scope |
| `ProcessorState` | IDLE → CONNECTING → READY → PAUSED / FAILED / STOPPED |
| `ProcessorStatistics` | Per-type count/amount tracking |

## Scenarios

### A processor with input/output filters

```java
var processor = new StringToIntProcessor();
var ctx = new DefaultContext();
processor.addInputFilter(new ValidationFilter<>(String.class, s -> !s.isBlank()));
processor.addOutputFilter(new ValidationFilter<>(Integer.class, i -> i > 0));
processor.consume(ctx, "42", "invalid", "7"); // accept() receives [42, 7]
processor.submit(ctx, 100);                   // produce() receives ["100"]
```

### Composing processors in a pipeline

A `DP<I,O>`'s `accept` output is another processor's `consume` input —
protocol modules chain this way (e.g. codec DF → protocol state machine →
application handler). See [doc/COMPARISON.md](../../doc/COMPARISON.md) for
the design rationale.

## Testing

No transport to fake: instantiate the processor with a `DefaultContext`,
drive `consume`/`submit`, assert on `accept`/`produce` with latches for
async variants.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
