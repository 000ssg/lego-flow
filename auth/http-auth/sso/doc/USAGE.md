# sso — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — SSO session + SAML tooling over
the core SPI; no transport of its own.

## Entry Points

| Class | Role |
|-------|------|
| `SsoManager` | `new SsoManager(SsoConfig, JwtTokenProvider)` — single sign-on sessions across services |
| `SsoSession` / `SsoConfig` | Session state + domain/cookie/timeout config |
| `SamlAuthnRequest` / `SamlPostBinding` / `SamlAssertionParser` | SAML 2.0: AuthnRequest build, POST binding, assertion parse |
| `SamlSignatureValidator` / `SamlEncryptedAssertion` | Signature + encrypted-assertion handling |
| `SamlLogout` / `SamlConfig` | Single logout flow + SP config |
| `ReverseProxySso` | `new ReverseProxySso(config[, SessionManager])` — IdP-behind-proxy mode |
| `AuthHeaderInjector` | Forwards the authenticated principal downstream |

## Scenarios

### SSO login and replay

```java
var manager = new SsoManager(config, jwtProvider);
```

The manager mints an `SsoSession` bound to a signed JWT (the core
leaf's `JwtTokenProvider`); each protected service verifies the same
token instead of re-authenticating.

### SAML metadata

`SamlAuthnRequest` builds the login redirect; `SamlPostBinding`
carries the assertion back; `SamlAssertionParser` +
`SamlSignatureValidator` extract and verify the subject.

## Demos

In the `demos` module (`ssg.legoflow.http.auth.sso.demo`):
`DemoSsoAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
