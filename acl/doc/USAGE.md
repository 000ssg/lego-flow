# acl — Usage

> Tier model: [root doc/USAGE.md](../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../AGENTS.md)

**Branch status**: shared library — authorization domains, key/cert
generation, and security-context factories; it owns no protocol session
or transport.

## Entry Points

| Class | Role |
|-------|------|
| `AclDomain` / `AclDomainBuilder` | Domain model: roles, users, groups, URI-based rules |
| `AclRule` | Rule with `Control` (allow/deny) and `AccessLevel` |
| `Role` / `User` / `Group` | Identity primitives |
| Loaders | `JsonAclLoader`, `XmlAclLoader`, `YamlAclLoader`, `PropertiesAclLoader` — `load(Path/InputStream/File) → AclDomain` |
| `SslContexts` | TLS context factories from a domain's certificates |
| `SshKeyGenerator` / `SshKeyPair` | SSH key generation |
| `CertificateFactory` / `DomainCerts` | Per-domain certificate generation |
| `SaslUtilities` | SASL helper glue |

## Scenarios

### Build a domain in code

```java
var domain = new AclDomainBuilder()
        .name("demo")
        .role("admin")
        .withCerts()
        .build();
```

The same domain loads from config files — `JsonAclLoader.load(path)`
(and the XML/YAML/Properties siblings) produce an equivalent
`AclDomain` for deployment-time configuration.

### Secure a service

`SslContexts` builds the TLS context from the domain's certificates
(`CertificateFactory` generates them when `withCerts()` is set) and
`SaslUtilities` wires SASL exchanges for the protocol modules that
authenticate against the domain.

## Demos

The `acl` library is exercised through the protocol modules that
authenticate against it (http-auth, ssh, …) rather than its own demo.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
