# acl — Module-Specific Notes

> **Project-wide conventions**: See [root AGENTS.md](../AGENTS.md) for requirements documentation, architecture practices, git commit rules, coding conventions, testing practices, JDK 25 features, and dual API design.
>
> This file only covers module-specific details not covered by the root guide.

## Package Structure

- `ssg.legoflow.acl.model` — Domain model (AclDomain, User, Group, Role, AclRule, CertificateEntry)
- `ssg.legoflow.acl.cert` — Certificate generation (CertificateFactory, DomainCerts)
- `ssg.legoflow.acl.config` — Configuration loaders (Properties, JSON, YAML, XML)
- `ssg.legoflow.acl.ssl` — SSL/TLS utilities (SslContexts)
- `ssg.legoflow.acl.key` — SSH key generation (SshKeyGenerator, SshKeyPair)
- `ssg.legoflow.acl.sasl` — SASL/protocol auth helpers (SaslUtilities)
- `ssg.legoflow.acl` — Builder, TestDomain

## Model Invariants

- `User.joinGroup` / `leaveGroup` are BIDIRECTIONAL — the user's group set and
  `Group.members` must move together (`Group.addMember` is idempotent). The
  domain builder wires the same pair from both the user-side and group-side
  specs, so both sides must tolerate repeated joins.
- `Group.members()` / `User.groups()` are the two views of the same
  association — test them together, never one without the other.

## Config Loaders (manual parsers, no external deps)

- All four loaders (`Json/Properties/Xml/YamlAclLoader`) build through
  `AclDomainBuilder`; only the `domain` section/key is required, the other
  sections are optional.
- The parsers are MINIMAL subsets, not full formats:
  - JSON: objects, arrays, string/long/boolean scalars; the tokenizer is
    quote-aware (string contents never split tokens).
  - YAML: block mappings, lists of block mappings with continuation keys,
    scalar items. Multi-value fields are single scalars — comma strings and
    nested value-lists are NOT split/parsed.
  - XML: attribute-only elements, nested under `<domain>`; `SimpleXmlParser`
    is position-based (no escaping support).
- Regression guards for the D-41 parser fixes (do not weaken):
  - `XmlAclLoaderTest` asserts attribute values CHARACTER-EXACT (the old
    `attr()` off-by-one dropped the first character of every value).
  - `YamlAclLoaderTest` parses a nested document with an explicit numeric
    `keySize` (the old `(int)` cast CCE'd on the parser's `Long`).
  - `JsonAclLoaderTest` round-trips a comma INSIDE a string description
    (quote-aware tokenizer).

## Testing

- Model tests: role resolution, group inheritance, ACL rule evaluation
- Certificate tests: self-signed, CA-signed, PKCS12 generation
- SSL tests: full handshake with SSLEngine (client + server)
- Config loader contract suites (D-41 heavy tier): full-schema
  parses asserting the whole object graph (roles with permission sets, groups
  with roles + members, ACLs incl. DENY-over-ALLOW precedence, users with
  password hashing + role/group wiring, end-to-end `isAllowed`), the
  defaults arms, the error branches (missing `domain` section / `domain.name` /
  `<acl>.uri` / `<user>.password`), withCerts (CA + one signed cert per user),
  and the File/Path load bridges.
