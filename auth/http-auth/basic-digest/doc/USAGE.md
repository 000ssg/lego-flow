# basic-digest — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — Basic and Digest schemes over the
core SPI; no transport of its own.

## Entry Points

| Class | Role |
|-------|------|
| `BasicAuthScheme` | `new BasicAuthScheme(BasicUserStore)` — RFC 7617 |
| `DigestAuthScheme` | `new DigestAuthScheme(NonceManager[, algorithm, qop[, proxyMode]])` — RFC 7616 |
| `InMemoryUserStore` / `BasicUserStore` / `HashedPasswordStore` | Credential stores (plaintext + salted-hash) |
| `NonceManager` | Digest nonces with lifetime + replay rejection |
| `BasicCredentials` / `DigestChallenge` / `DigestCredentials` | Wire models |

## Scenarios

### Protect a route with Digest

```java
var nonces = new NonceManager();
var scheme = new DigestAuthScheme(nonces, "MD5", "auth");
var registry = new AuthSchemeRegistry().register(scheme);
```

The client answers the `WWW-Authenticate` challenge with
`DigestCredentials` (username/realm/nonce/response); `NonceManager`
rejects stale and replayed nonces.

## Demos

In the `demos` module (`ssg.legoflow.http.auth.basic.demo`):
`DemoBasicDigestAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
