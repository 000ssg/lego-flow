# ldap — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: unified on the service branch (WIP D-21) — the socket
variant was removed; `LdapService` (server) and `LdapClientService`
(client) run over `DataChannel` with `PipelineLdapTransport`, and tests
use `InMemoryLdapTransport` pairs.

## Entry Points

| Class | Role |
|-------|------|
| `LdapClient` | `fromStreams(in, out)`; `bind`/`bindAnonymous`, `search`, `searchPaged`, `compare`, `add`, `delete`, modify, rename, abandon |
| `LdapService` | Server service: `LdapService.builder(host, port).backend(backend).build()` |
| `DirectoryBackend` / `InMemoryDirectoryBackend` | Storage SPI; `addEntry(dn, attributes)` for the in-memory backend |
| `DistinguishedName` / `DnParser` / `Rdn` | RFC 4514 DN parse/serialize |
| `SearchFilter` / `FilterParser` | LDAP filter AST + `parse("(attr=val)")` |
| `PagedResultsControl` / `SortControl` | RFC 3496 / RFC 2849 controls |
| `LdapCodec` / `LdapFilterCodec` | BER wire format (built on network/common) |

## Scenarios

### In-memory directory, bind and search

```java
var backend = new InMemoryDirectoryBackend();
backend.addEntry("dc=example,dc=com",
        List.of(LdapAttribute.of("dc", "example"),
                LdapAttribute.of("objectClass", "domain")));
var service = LdapService.builder("127.0.0.1", port).backend(backend).build();

var client = LdapClient.fromStreams(in, out);          // over the service connection pair
client.bind("cn=admin,dc=example,dc=com", "secret");
var entries = client.search("dc=example,dc=com", SearchScope.SUBTREE,
        FilterParser.parse("(objectClass=*)"));
```

### Paged result sets

`client.searchPaged(baseDn, scope, filter, pageSize)` walks the
RFC 3496 paged-results control until the directory reports the final
page — the entry list returned is the union of all pages.

## Demos

In the `demos` module (`ssg.legoflow.network.ldap.demo`): `DemoLdapAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
