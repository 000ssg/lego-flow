# http-auth/core — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — the scheme SPI and primitives the
other http-auth leaves implement; it plugs into the web/http request
path and owns no transport.

## Entry Points

| Class | Role |
|-------|------|
| `AuthenticationScheme` | The SPI: scheme name, authenticate/challenge against `AuthContext` |
| `AuthSchemeRegistry` | `new AuthSchemeRegistry().register(scheme)`; `get(schemeName)` dispatch |
| `AuthFilter` / `AuthMiddleware` | Request-path integration for the web/http server |
| `AuthContext` / `AuthPrincipal` / `AuthCredentials` / `AuthResult` | Per-request state; `AuthContext.ofRealm(realm)` for tests |
| `JwtTokenProvider` | `JwtTokenProvider.hmac256(secret, issuer, lifetime)` / `rsa256(…)` — issue + verify JWTs |
| `SessionManager` / `SessionStore` / `InMemorySessionStore` | `SessionManager(SessionStore)` — server-side sessions + `SessionCookie` |

## Scenarios

### Register schemes and filter a request

```java
var registry = new AuthSchemeRegistry().register(scheme);
Optional<AuthenticationScheme> resolved = registry.get("Basic");
var context = AuthContext.ofRealm("demo");
```

The web/http `AuthFilter` takes the registry and runs the scheme
against each request — the challenge/credential loop is exactly the
`AuthenticationScheme` interface.

### Issue and verify JWTs

```java
var jwt = JwtTokenProvider.hmac256("secret", "demo", Duration.ofHours(1));
```

`BearerAuthScheme` (oauth leaf) verifies against the same provider.

## Demos

In the `demos` module (`ssg.legoflow.http.auth.demo`):
`DemoHttpAuthCoreAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
