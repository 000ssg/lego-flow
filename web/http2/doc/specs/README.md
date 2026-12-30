# HTTP/2 — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc9113.txt](rfc9113.txt) | RFC 9113 — HTTP/2 (connection preface, frame types, stream state machine, flow control) | https://www.rfc-editor.org/rfc/rfc9113.txt |
| [rfc7541.txt](rfc7541.txt) | RFC 7541 — HPACK: Header Compression for HTTP/2 (static table, dynamic table, Huffman coding) | https://www.rfc-editor.org/rfc/rfc7541.txt |

The RFC 9113 §3.5 connection preface (`PRI * HTTP/2.0` + the 9110-compliant
SETTINGS exchange), the frame-type numbering (§6), and the HPACK static table
(§2.3.1, RFC 7541) are pinned against the spec text in the module's frame
codec tests.
