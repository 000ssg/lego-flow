# ansi — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `ANSITerminal` | ANSI escape-sequence emulation: `ANSITerminal.create(TerminalConfig)`; registered as `"ansi"` |

## Scenarios

### Emulate ANSI output

```java
var terminal = ANSITerminal.create(config);
terminal.feed("\033[1;31malert\033[0m\r\n");
List<String> lines = terminal.render();   // attributes resolved per cell
```

The same `Terminal` interface applies — `render()` returns the visible
rows with cursor/attribute state intact.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.ansi.demo`):
`ANSIDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
