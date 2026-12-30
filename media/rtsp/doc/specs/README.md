# RTSP — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [rfc7826.txt](rfc7826.txt) | RFC 7826 — Real-Time Streaming Protocol Version 2.0 (RTSPv2; the only published version of RTSP, obsoletes RFC 2326) | https://www.rfc-editor.org/rfc/rfc7826.txt |
| [rfc4566.txt](rfc4566.txt) | RFC 4566 — SDP: Session Description Protocol (the `content`/`Content` headers and the session media descriptions RTSP descriptions carry) | https://www.rfc-editor.org/rfc/rfc4566.txt |

The RTSP request/response grammar (RFC 7826: method lines, the CSeq
counter, the `Session` header, and the 1xx/2xx/3xx/4xx/5xx response codes)
is pinned against the RFC text in the module's message codec tests.
