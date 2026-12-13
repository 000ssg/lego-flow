# telnet-base — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: shared library — parser, command/option model, and
connection wrapper; it owns no transport. The branch decision
(WIP D-24, both kept) applies to the gateway, which hosts the session.

## Entry Points

| Class | Role |
|-------|------|
| `TelnetParser` | Byte-stream parser: feeds the wire into a `TelnetListener` (data, commands, option negotiation) |
| `TelnetCommand` | IAC command codes (WILL/WO/DO/DON, SB/SE, …) |
| `TelnetOption` | Option codes (ECHO, NAWS, TTYPE, LINEMODE, …) |
| `TelnetConnection` | Connection wrapper over a stream |
| `TelnetOutputStream` | Escaping-aware output (IAC doubling) |
| `TelnetListener` | Callback interface for parsed events |

## Scenarios

### Parse a byte stream

Construct `TelnetParser` with a `TelnetListener` and feed it stream
bytes — it demarcates IAC sequences, reassembles subnegotiations, and
emits data/command events to the listener. `TelnetOutputStream` applies
the inverse (IAC doubling) on the way out.

## Demos

In the `demos` module (`ssg.legoflow.network.telnet.base.demo`):
`TelnetDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
