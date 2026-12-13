# terminals-base — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — the terminal emulation kernel; it owns
no transport. Terminals are driven through `feed()` by the telnet
gateway sessions and by tests, never by sockets directly.

## Entry Points

| Class | Role |
|-------|------|
| `Terminal` | The interface: `feed(byte[]/String)`, `render() → List<String>`, `cursor()`, `currentAttr()` |
| `TerminalFactory` | `create(type)` / `create(type, config)` / `lookup` / `register` — type registry ("vt100", "ansi", …) |
| `TerminalConfig` | Size, charset, and feature configuration |
| `EscapeParser` / `CSIParams` | Escape-sequence state machine shared by all terminals |
| `DisplayModel` / `Screen` / `Cursor` / `Character` / `TermAttr` | The screen state |
| `KeyTranslator` | Keyboard → escape-sequence mapping |
| `TerminalEvent` / `TerminalEventListener` | Notification of screen updates |
| `AbstractTerminal` | Base implementation for the per-terminal leaves |

## Scenarios

### Create, feed, render

```java
var terminal = TerminalFactory.create("vt100");
terminal.feed("hello\r\n\033[2J");   // text, then clear-screen CSI
List<String> lines = terminal.render();
```

Every per-terminal leaf registers its type with the factory, so
callers program against `Terminal` and pick the emulation by name.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.base.demo`):
`TerminalDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
