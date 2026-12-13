# telnet-negotiation — Usage

> Tier model: [root doc/USAGE.md](../../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../../AGENTS.md)

**Branch status**: shared library — the option-negotiation state
machine; it owns no transport. The branch decision (WIP D-24, both
kept) applies to the gateway.

## Entry Points

| Class | Role |
|-------|------|
| `OptionNegotiator` | State machine over WILL/WO/DO/DON; `negotiate(command, option) → TelnetCommand` |
| `OptionRecord` / `OptionState` | Per-option negotiated state |
| Handlers | `BinaryHandler`, `NAWSHandler`, `TTYPEHandler`, `LinemodeHandler`, `NewEnvHandler`, `SpeedHandler` — one per option family |
| `GatewayNegotiator` | Preconfigured negotiator wiring the handlers for gateway use |

## Scenarios

### Answering option requests

```java
var negotiator = new OptionNegotiator();
TelnetCommand reply = negotiator.negotiate(TelnetCommand.WILL, TelnetOption.NAWS.code());
```

Attach the negotiator to a gateway client/server — the handlers track
subnegotiation payloads (terminal size, type, line mode) and the
negotiator produces the DO/DON/WILL/WO replies.

## Demos

In the `demos` module (`ssg.legoflow.network.telnet.negotiation.demo`):
`NegotiationDemo`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
