# rpc/grpc — Usage

> Tier model: [root doc/USAGE.md](../../../doc/USAGE.md) · Conventions: [root AGENTS.md](../../../AGENTS.md)

**Branch status**: service-only — `GrpcServer`/`GrpcChannel` over the
injected transport; `GrpcFrameCodec` does the length-prefixed framing,
`ProtobufCodec` the wire format.

## Entry Points

| Class | Role |
|-------|------|
| `ProtobufCodec` | All protobuf wire types: varint, zigzag, fixed32/64, length-delimited, packed, maps, oneofs, nested messages |
| `GrpcFrameCodec` | 1-byte compressed flag + 4-byte length + data framing |
| `GrpcServer` | Service registry, interceptor chain, dispatch for all four call types |
| `GrpcChannel` | Client connection (loopback mode for tests, authority-based for remote) |
| `GrpcStub` | Dynamic stub over a channel + service descriptor |

## Scenarios

### Unary + streaming calls

Register a service on `GrpcServer`, open a `GrpcChannel`, and call
through a `GrpcStub` — unary, server-streaming, client-streaming, and
bidirectional all share the registry + framing path (the four call
types are the dispatch cases).

### Interceptors

Wrap the dispatch with an interceptor chain (auth, metrics) — the
chain runs for every call type without touching the service code.

## Demos

In the `demos` module (`ssg.legoflow.grpc.demo`): `CalculatorService`,
`ChatService`, `UploadService` (streaming), `FileDownloadService`,
`DemoGrpcAll`.

## References

- [README](../README.md) · [Architecture](ARCHITECTURE.md) · [Compliance](COMPLIANCE.md)
