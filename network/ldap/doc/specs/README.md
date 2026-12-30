# LDAP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc4511.txt](rfc4511.txt) | RFC 4511 — Lightweight Directory Access Protocol (LDAP): The Protocol (LDAPv3 message format, the protocol operations) | https://www.rfc-editor.org/rfc/rfc4511.txt |
| [rfc4514.txt](rfc4514.txt) | RFC 4514 — Lightweight Directory Access Protocol (LDAP): String Representation of Distinguished Names | https://www.rfc-editor.org/rfc/rfc4514.txt |
| [rfc4515.txt](rfc4515.txt) | RFC 4515 — Lightweight Directory Access Protocol (LDAP): String Representation of Search Filters | https://www.rfc-editor.org/rfc/rfc4515.txt |

The LDAP message envelope (RFC 4511 §2: messageId + protocolOp +
controls, the 2/4-byte length framing) and the DN/filter string syntaxes
(RFC 4514 §2, RFC 4515 §2) are pinned against the RFC texts in the
module's codec tests.
