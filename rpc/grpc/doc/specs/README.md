# gRPC — Reference Specifications (local copies)

Local copies of the specifications the implementation is verified against,
with source URLs. Per the project doc/specs convention, these are the
canonical reference texts for protocol-accuracy work in this module.

| File | Specification | Source |
|------|---------------|--------|
| [PROTOCOL-HTTP2.md](PROTOCOL-HTTP2.md) | gRPC over HTTP/2 Protocol Definition (grpc/grpc, pinned at commit `cf61c7d62a1a7f43b9d2ea6488186bc14fc41a8c`) — the de facto gRPC wire protocol: 5-byte frame header (1 compression flag + 4 big-endian length), trailer metadata, status mapping, and the `grpc-status`/`grpc-message` semantics | https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-HTTP2.md |

gRPC has no RFC; the grpc/grpc PROTOCOL-HTTP2.md is the normative wire
reference (the reference implementation for interop is the Python grpcio
stack). The HTTP/2 framing it rides on is RFC 9113 (pinned in
[web/http2/doc/specs](../../web/http2/doc/specs/README.md)).
