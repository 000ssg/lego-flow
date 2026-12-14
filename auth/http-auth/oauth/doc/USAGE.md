# oauth — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: shared library — OAuth 2.0/OIDC over the core SPI;
no transport of its own.

## Entry Points

| Class | Role |
|-------|------|
| `OAuth2Client` | `new OAuth2Client(OAuth2Config)` — authorization-code + PKCE, refresh |
| `OAuth2Config` | `OAuth2Config.builder()` — endpoints, client id/secret |
| `OAuth2AuthorizationServer` | Server side: `OAuth2ClientRegistry`, `AuthorizationCodeStore`, `TokenStore` |
| `PkceChallenge` / `TokenRequest` / `AuthorizationRequest` | RFC 8252/6749 flow types |
| `BearerAuthScheme` | Bearer tokens verified by a `JwtTokenProvider` and/or `TokenStore` |
| OIDC | `OidcDiscovery`, `OpenIdConnectClient`, `IdToken`, `JwkSet`/`JwkSetFetcher`, `UserInfo` |

## Scenarios

### Authorization-code flow with PKCE

```java
var config = OAuth2Config.builder()/* endpoints, client id */.build();
var client = new OAuth2Client(config);
```

The client builds the `AuthorizationRequest` (with a `PkceChallenge`),
exchanges the code for an `OAuth2TokenResponse`, and refreshes via
`TokenRequest`; `BearerAuthScheme` protects routes with the resulting
access token.

### OIDC login

`OidcDiscovery` fetches the issuer's metadata; `JwkSetFetcher` pulls
the signing keys; `OpenIdConnectClient` validates the `IdToken` and
resolves `UserInfo`.

## Demos

In the `demos` module (`ssg.legoflow.http.auth.oauth2.demo`):
`DemoOAuthAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
