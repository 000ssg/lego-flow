# tn3270 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `TN3270Terminal` | IBM 3270 emulation: field-oriented input, EBCDIC screen rendering: `TN3270Terminal.create(TerminalConfig)`; registered as `"tn3270"` / `"3270"` |
| `TN3270DataStreamParser` | 3270 binary data stream (BDT) → `DataStreamRecord`s (send commands, field attributes) |
| `TN3270Screen` | 3270 screen layout (24×80 grid, field boundaries) |
| `TN3270FieldAttr` | Per-field attribute words (cursor/attention, field start) |
| `TN3270KeyboardMap` | The 32-key 3270 keyboard |

## Scenarios

### Parse a 3270 data stream

```java
var parser = new TN3270DataStreamParser();
List<TN3270DataStreamParser.DataStreamRecord> records = parser.parse(bdt);
```

Each record is a send command (write/erase/cursor) or a field
attribute word; the terminal applies them to `TN3270Screen` so
`render()` shows the host display.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.tn3270.demo`):
`TN3270Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
