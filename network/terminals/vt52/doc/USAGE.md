# vt52 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `VT52Terminal` | DEC VT52 emulation (the 1971 baseline: no cursor addressing, line-oriented commands): `VT52Terminal.create(TerminalConfig)`; registered as `"vt52"` |

## Scenarios

### Emulate VT52 control sequences

```java
var terminal = VT52Terminal.create(config);
terminal.feed("line one\r\n\033E");   // \033E = index (scroll up)
List<String> lines = terminal.render();
```

Useful as the reference point for the VT100+ leaves: every sequence the
VT52 understands is handled here before the CSI extensions exist.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.vt52.demo`):
`VT52Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
