# ACL Requirements

Append-only history.

## Commit: (acl) — ACL Module (2026-09-02)

### Request
> "create new module 'acl' under root with generic ACL management engine: users, groups, roles, domains, certificates, ACL rules (named resource access with control/accessLevel), config loaders (properties, YAML, JSON, XML), pre-built TestDomain with 10-year certs, SSL testing utilities"

### Implementation
- Domain model: AclDomain, User, Group, Role, AclRule, CertificateEntry
- Certificate generation: self-signed, CA-signed, PKCS12 keystores
- SSL utilities: SSLContext/SSLEngine creation from domain certs
- 4 config loaders: Properties, JSON, YAML, XML (JDK-only parsers)
- AclDomainBuilder: fluent API
- TestDomain: pre-built with 4 roles, 4 groups, 9 users, ACL rules, CA-signed certs
- Comprehensive tests: model, resolution, ACL rules, certs, SSL handshake, config loaders

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (the per-suite '24 tests' count in the D-41 config-loader contract-suite bullet); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `README.md` — the dependency line corrected: the non-test deps are `slf4j-api` + BouncyCastle (compile scope, for certificate generation).
- `AGENTS.md` — the Package Structure gained the missing `ssg.legoflow.acl.key` (SshKeyGenerator, SshKeyPair) and `ssg.legoflow.acl.sasl` (SaslUtilities) packages.
- `CLAUDE.md` — created as the symlink to `AGENTS.md` (every module CLAUDE.md is a symlink).
