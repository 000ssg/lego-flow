# spnego — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — the `Negotiate` scheme over the
core SPI, delegating to the gssapi leaf; no transport of its own.

## Entry Points

| Class | Role |
|-------|------|
| `NegotiateAuthScheme` | `new NegotiateAuthScheme(SpnegoConfig)` — RFC 4559: wraps the GSS token chain in the `Authorization: Negotiate` header |
| `SpnegoConfig` | `SpnegoConfig.builder()` — target service principal, flags |

## Scenarios

### Kerberos over HTTP

```java
var config = SpnegoConfig.builder()/* service principal */.build();
var scheme = new NegotiateAuthScheme(config);
var registry = new AuthSchemeRegistry().register(scheme);
```

The client's first request carries a GSS token; the server answers
`401 WWW-Authenticate: Negotiate <token>` and the chain continues
until the context establishes (mutual auth + optional integrity/
confidential). The token itself is handled by
`auth/gssapi`'s `GssContextFactory`.

## Demos

In the `demos` module (`ssg.legoflow.http.auth.spnego.demo`):
`DemoSpnegoAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
