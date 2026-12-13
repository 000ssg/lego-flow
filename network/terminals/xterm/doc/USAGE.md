# xterm — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `XTERMTerminal` | XTerm-style emulation: 256/true color, OSC (title, hyperlinks), DEC private modes, app cursor/keypad: `XTERMTerminal.create(TerminalConfig)`; registered as `"xterm"` / `"xterm-256color"` |

## Scenarios

### Emulate a modern terminal

```java
var terminal = XTERMTerminal.create(config);
terminal.feed("\033]0;my title\007");    // OSC title
terminal.feed("\033[38;2;255;0;0mred\033[0m\r\n");   // true color
List<String> lines = terminal.render();
```

The superset terminal of the family — the reference for sequences the
protocol demos produce (OSC, wide SGR, private modes).

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.xterm.demo`):
`XTERMDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
