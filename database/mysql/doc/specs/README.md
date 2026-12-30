# MySQL — Reference Specifications (pointer only)

Per the project doc/specs convention, this module pins its specification by
URL. The MySQL Client/Server Protocol is **not** published as a standalone
document: it is defined by the vendor's version-tracked online manual
(MySQL 8.0 Reference Manual, Chapter 14 — *MySQL Client/Server Protocol*),
and the reference implementation for interop is the MySQL server itself.
There is no canonical single-version file to cache, so no local copy is
stored (the URL pin below is the reference).

| Specification | Pinned version | Source |
|---------------|----------------|--------|
| MySQL Client/Server Protocol (handshake, packet framing, COM_* commands, authentication) | MySQL 8.0 Reference Manual, Chapter 14 (current 8.0 release) | https://dev.mysql.com/doc/refman/8.0/en/protocol.html |

Packet framing (3-byte little-endian length + 1-byte sequence, the
14/7/12/24-byte handshake v10 layout, and the `caching_sha2_password` /
`mysql_native_password` authentication flows) is pinned against the manual
in the module's codec tests.
