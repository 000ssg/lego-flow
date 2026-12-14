# vt100 — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: service-only — terminal emulation library; no
transport of its own (driven through `Terminal.feed()`).

## Entry Points

| Class | Role |
|-------|------|
| `VT100Terminal` | DEC VT100 emulation: cursor addressing, erase, scroll regions, DECAWM, SGR color: `VT100Terminal.create(TerminalConfig)`; registered as `"vt100"` |

## Scenarios

### Emulate a VT100 session

```java
var terminal = VT100Terminal.create(config);
terminal.feed("\033[H\033[2J");        // home + clear
terminal.feed("status: ok\r\n");
List<String> lines = terminal.render();
```

The telnet gateway's default session terminal ("vt100" in
`TelnetServer.Builder.terminalType`) instantiates this class through
`TerminalFactory`.

## Demos

In the `demos` module (`ssg.legoflow.network.terminals.vt100.demo`):
`VT100Demo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
