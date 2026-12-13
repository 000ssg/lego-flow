# gssapi — Usage

> Tier model: [root doc/USAGE.md](../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../AGENTS.md)

**Branch status**: shared library — GSS-API/Kerberos context management
on top of the JDK's `GSSManager`; no transport of its own (consumed by
the spnego http-auth scheme and ssh GSS authentication).

## Entry Points

| Class | Role |
|-------|------|
| `GssContextFactory` | `createClientContext(config, targetPrincipal)`, `createServerContext(config)`, `createSpnegoClientContext(…)` |
| `GssContextWrapper` | Wraps `GSSContext`: wrap/unwrap tokens, lifecycle, security context state |
| `GssConfig` | `GssConfig.builder()` — mechanism, credentials, flags |
| `KerberosCredentialManager` | Ticket cache / credential handling |
| `SpnegoTokenHandler` | Token-chaining helper for the SPNEGO `Negotiate` scheme |
| `GssOids` | Mechanism OID constants |

## Scenarios

### Mutual authentication exchange

```java
var client = GssContextFactory.createClientContext(config, "host/server@REALM");
var server = GssContextFactory.createServerContext(config);
```

The exchange is step-by-step token-in/token-out through the
`GssContextWrapper` (wrap/unwrap) until the security context
establishes.

The spnego scheme (`auth/http-auth/spnego`) and the ssh GSS auth
method both drive this factory — the exchange is token-in/token-out,
so it runs over HTTP headers or the SSH auth channel unchanged.

## Demos

In the `demos` module (`ssg.legoflow.auth.gssapi.demo`):
`DemoGssapiAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
