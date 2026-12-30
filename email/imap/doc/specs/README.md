# IMAP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc9051.txt](rfc9051.txt) | RFC 9051 — Internet Message Access Protocol (IMAP), Version 4rev2 (the core protocol: state machine, commands, responses, literal transfer; obsoletes RFC 3501) | https://www.rfc-editor.org/rfc/rfc9051.txt |
| [rfc2177.txt](rfc2177.txt) | RFC 2177 — IMAP4 IDLE command | https://www.rfc-editor.org/rfc/rfc2177.txt |
| [rfc2342.txt](rfc2342.txt) | RFC 2342 — IMAP4 Namespace | https://www.rfc-editor.org/rfc/rfc2342.txt |
| [rfc3691.txt](rfc3691.txt) | RFC 3691 — Internet Message Access Protocol (IMAP) UNSELECT command | https://www.rfc-editor.org/rfc/rfc3691.txt |
| [rfc5256.txt](rfc5256.txt) | RFC 5256 — Internet Message Access Protocol: SORT and THREAD Extensions | https://www.rfc-editor.org/rfc/rfc5256.txt |
| [rfc5258.txt](rfc5258.txt) | RFC 5258 — Internet Message Access Protocol version 4: LIST Command Extensions | https://www.rfc-editor.org/rfc/rfc5258.txt |
| [rfc6851.txt](rfc6851.txt) | RFC 6851 — Internet Message Access Protocol (IMAP): MOVE Extension | https://www.rfc-editor.org/rfc/rfc6851.txt |
| [rfc7162.txt](rfc7162.txt) | RFC 7162 — IMAP Extensions: Quick Flag Changes Resynchronization (CONDSTORE) and Quick Mailbox Resynchronization (QRESYNC) | https://www.rfc-editor.org/rfc/rfc7162.txt |
| [rfc7888.txt](rfc7888.txt) | RFC 7888 — IMAP4 Non-synchronizing Literals (the `{N+}` literal; its EHLO capability token is `LITERAL+`) | https://www.rfc-editor.org/rfc/rfc7888.txt |

The IMAP4 state machine (RFC 9051 §2.2: Not Authenticated / Authenticated /
Selected / Logged Out), the command/response grammar, and the atom vs
quoted-string vs literal parsing are pinned against the RFC texts in the
module's codec tests.
