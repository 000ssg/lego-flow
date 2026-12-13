# vt400 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `VT400Terminal` | DEC VT400 series (VT420/VT460/VT462): wide SGR, application keypad, window manipulation, wide characters: `VT400Terminal.create(TerminalConfig)`; registered as `"vt400"` |

## Scenarios

### Emulate VT400-class output

```java
var terminal = VT400Terminal.create(config);
terminal.feed("\033[1m\033[38;5;208mhot path\033[0m\r\n");
List<String> lines = terminal.render();   // 256-color SGR resolved
```

The widest SGR/color space of the VT line; useful for pinning
256-color sequences that the narrower leaves must reject or degrade.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.vt400.demo`):
`VT400Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
