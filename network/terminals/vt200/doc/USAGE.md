# vt200 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `VT200Terminal` | DEC VT200/VT220/VT320 extensions on top of the VT100 base: `VT200Terminal.create(TerminalConfig)`; registered as `"vt200"` |

## Scenarios

### Emulate VT200-class output

```java
var terminal = VT200Terminal.create(config);
terminal.feed("\033[1;1Htable\r\n\033G");   // column 1, then cursor to tab stop
List<String> lines = terminal.render();
```

Extends the VT100 sequence set (extended cursor addressing, page
functions, tab stops); everything VT100 does works here too.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.vt200.demo`):
`VT200Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
