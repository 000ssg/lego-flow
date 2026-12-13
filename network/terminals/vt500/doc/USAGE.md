# vt500 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `VT500Terminal` | DEC VT500/VT510/VT520/VT525 (ANSI/ECMA-48 based, DEC private modes): `VT500Terminal.create(TerminalConfig)`; registered as `"vt500"` |

## Scenarios

### Emulate VT500-class output

```java
var terminal = VT500Terminal.create(config);
terminal.feed("report\r\n\033[?25h");   // show cursor (DEC private mode)
List<String> lines = terminal.render();
```

The ECMA-48/ISO 6429 branch of the VT family: the same CSI grammar as
the ANSI leaves with the DEC private-mode extensions layered on.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.vt500.demo`):
`VT500Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
