# XMPP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc6120.txt](rfc6120.txt) | RFC 6120 — XMPP Core (stream management, stanza grammar, element structure) | https://www.rfc-editor.org/rfc/rfc6120.txt |
| [rfc6121.txt](rfc6121.txt) | RFC 6121 — XMPP Extensions (IQ/JEP process reference) | https://www.rfc-editor.org/rfc/rfc6121.txt |
| [rfc6122.txt](rfc6122.txt) | RFC 6122 — Jabber Registrar: Data Forms (JID grammar) | https://www.rfc-editor.org/rfc/rfc6122.txt |
| [xep-0323.pdf](xep-0323.pdf) | XEP-0323 — Version (server version discovery) | https://xmpp.org/extensions/xep-0323.html |
| [xep-0347.pdf](xep-0347.pdf) | XEP-0347 — HTTP File Upload | https://xmpp.org/extensions/xep-0347.html |
| [xep-0325.pdf](xep-0325.pdf) | XEP-0325 — Last Seen | https://xmpp.org/extensions/xep-0325.html |

The XML stream envelope (`<stream:stream ...>`, `to`/`from`/`id` attributes,
end-stream conditions RFC 6120 §4.6), the stanza types (§4.7), and the JID
grammar (RFC 6122) are pinned against the RFC texts in the module's stream
and stanza codec tests.
