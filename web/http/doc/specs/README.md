# HTTP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc9110.txt](rfc9110.txt) | RFC 9110 — HTTP Semantics (methods, status codes, header fields, caching rules) | https://www.rfc-editor.org/rfc/rfc9110.txt |
| [rfc9112.txt](rfc9112.txt) | RFC 9112 — HTTP/1.1 (message format, framing, connection management, pipeline semantics) | https://www.rfc-editor.org/rfc/rfc9112.txt |
| [rfc6455.txt](rfc6455.txt) | RFC 6455 — The WebSocket Protocol (handshake, frame format, masking, close handshake) | https://www.rfc-editor.org/rfc/rfc6455.txt |

The WebSocket upgrade handshake (101, `Sec-WebSocket-Accept =
Base64(SHA1(key + GUID))`) and the frame layout (FIN/opcode/mask/length)
are pinned against RFC 6455 §4.1/§4.4/§5.5/§5.6 in the module's codec tests.
