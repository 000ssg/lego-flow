# sip — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: both branches — `SipClientService` (service layer)
plus the in-process socket/transport entries used by tests and demos.

## Entry Points

| Class | Role |
|-------|------|
| `SipUserAgent` | `new SipUserAgent(aor, contactUri[, registrar])` — INVITE/ACK/BYE transaction and dialog driver, `close()` |
| `SipRegistrar` | `new SipRegistrar(domain)` — registration table (`RegistrationBinding`) |
| `SipRegistrationClient` | `new SipRegistrationClient(registrarUri, aor, contactUri)`; `register(int expires) → SipRequest` (REGISTER with expiry) |
| `SipDialog` / `DialogState` | Dialog state machine across transactions |
| `ViaHeader` / `CSeqHeader` / `AddressHeader` / `SipHeaders` | Header model (RFC 3261) |
| `SipCodec` / `SipMessage` / `SipMethod` / `SipUri` | Wire codec + message model |
| `SipClientService` | Service-layer client |

## Scenarios

### Register with a registrar

```java
var registrar = new SipRegistrar("example.com");
var client = new SipRegistrationClient(
        "sip:registrar.example.com",
        "sip:alice@example.com",
        "sip:alice@host.example.com");
SipRequest request = client.register(3600);   // 1-hour expires
```

### Invite and maintain a dialog

`SipUserAgent` builds the INVITE (SDP offer in the body, via
media/common), walks the 100/180/200 exchange, and tracks the dialog
through `SipDialog` for ACK/BYE and re-INVITEs.

## Demos

In the `demos` module (`ssg.legoflow.media.sip.demo`): `DemoSipAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
