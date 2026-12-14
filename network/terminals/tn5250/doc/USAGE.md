# tn5250 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `TN5250Terminal` | IBM 5250 emulation: display groups (37/39/42), field editing, EBCDIC: `TN5250Terminal.create(TerminalConfig)`; registered as `"tn5250"` / `"5250"` |
| `TN5250Screen` | 5250 screen model (24×80, display-group layout) |
| `TN5250FieldAttr` | Field descriptors (field id, control bits, type/length) |

## Scenarios

### Emulate a 5250 display group

```java
var terminal = TN5250Terminal.create(config);
terminal.feed(displayGroup);   // 5250 display group bytes
List<String> lines = terminal.render();
```

Field descriptors (`TN5250FieldAttr`) mark editable spans on the
`TN5250Screen`; `feed()` updates in place, `render()` shows the group.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.tn5250.demo`):
`TN5250Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
