# Lego Flow gRPC -- Google Remote Procedure Call Protocol

[![Java](https://img.shields.io/badge/Java-25+-orange.svg)](https://www.oracle.com/java/)
[![Maven](https://img.shields.io/badge/Maven-3.9+-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)]
[![Tests](https://img.shields.io/badge/Tests-389-brightgreen.svg)]()
[![Version](https://img.shields.io/badge/Version-0.3.0-SNAPSHOT-blue.svg)]()

Pure JDK implementation of the gRPC protocol over HTTP/2 with runtime protobuf encoding.
No external dependencies, no `.proto` code generation -- all descriptors are built at runtime.

## Architecture

```
ssg.legoflow.rpc.grpc/
  protobuf/      -- Protobuf wire format (varint, zigzag, all wire types, nested/repeated/packed/map/oneof)
  transport/     -- gRPC framing over HTTP/2 (length-prefixed messages, status codes, headers, compression, timeouts)
  metadata/      -- Typed key-value metadata for headers and trailers
  common/        -- Shared types (MethodDescriptor, MethodType, StatusException, GrpcCallRequest/GrpcCallResult)
  server/        -- gRPC server with service registry, interceptors, and call handlers + the service branch (GrpcServerService, real h2c TCP listener)
  client/        -- gRPC client with channel, dynamic stub, interceptors, and call options + the service branch (GrpcClientService, real h2c TCP)
  cluster/       -- Client-side load balancing (round-robin, least-request, consistent-hash), subchannels, health checking
```

Demo applications and the demo services (Calculator, FileDownload, Upload, Chat, `DemoGrpcAll`) live in the top-level `demos` module (`ssg.legoflow.rpc.grpc.demo`), not in this module.

## Call Types

| Type | Description | Example |
|------|-------------|---------|
| Unary | Single request, single response | Calculator.Add |
| Server Streaming | Single request, stream of responses | FileDownload.Download |
| Client Streaming | Stream of requests, single response | Upload.Upload |
| Bidi Streaming | Stream of requests and responses | Chat.Chat |

## Protobuf Wire Format

Implemented from scratch, supporting:

- Varint encoding (LEB128) for int32, int64, uint32, uint64, bool, enum
- ZigZag encoding for sint32, sint64
- Fixed-width 32-bit and 64-bit fields (fixed32, sfixed32, float, fixed64, sfixed64, double)
- Length-delimited fields (string, bytes, embedded messages)
- Repeated fields (both unpacked and packed encoding)
- Map fields (encoded as repeated key-value message entries)
- Oneof fields
- Nested messages

## gRPC over HTTP/2

- Method path format: `/package.ServiceName/MethodName`
- Content-Type: `application/grpc`, `application/grpc+proto`
- Request: HTTP/2 POST with gRPC headers, length-prefixed protobuf messages
- Response: HTTP/2 200 with length-prefixed messages, then trailers with `grpc-status` and `grpc-message`
- Message framing: 1-byte compressed flag + 4-byte big-endian length + protobuf bytes
- Compression: identity, gzip, deflate
- Timeout: `grpc-timeout` header as value + unit suffix (n, u, m, S, M, H), e.g. `300n`, `30M`, `2H`
- All 17 gRPC status codes

## Usage

### Server

```java
var server = new GrpcServer();
CalculatorService.register(server);

// Process an incoming request
var result = server.processRequest("/demo.Calculator/Add", requestData, metadata);
```

### Client (loopback for testing)

```java
var channel = new GrpcChannel(server);
var stub = new GrpcStub(channel, CalculatorService.serviceDescriptor());
var response = stub.unaryCall("Add", new ProtoMessage().setDouble(1, 3.0).setDouble(2, 4.0));
double result = response.getDouble(1); // 7.0
```

### Service branch (real h2c TCP)

The service branch speaks gRPC over a REAL cleartext HTTP/2 connection on
the manager-driven datapath (the HTTP/2 module's frame/HPACK layer underneath;
the gRPC message-level core on top). All four call types, the trailers-only
error shape, and custom metadata round trips — verified in module L3 E2E
(loopback TCP) and against the real grpcio stack in both roles
(`interop-tests`, the `interop-grpc` group).

```java
// Server
var grpc = new GrpcServer();
grpc.registry().registerService(service);
grpc.registry().registerUnaryHandler(path, (req, md) -> response);
var server = GrpcServerService.builder("127.0.0.1", 0, grpc)
        .name("grpc-server").build();
server.connect(ctx);

// Client (persistent multiplexed connection; one stream per call)
var client = GrpcClientService.builder("127.0.0.1", server.port())
        .name("grpc-client").build();
client.connect(ctx);
GrpcCallResult result = client.send(GrpcCallRequest.unary(method, request, metadata));
ProtoMessage response = result.message();   // or result.messages() for streaming
```

### Runtime descriptors

```java
var descriptor = MessageDescriptor.builder("Person")
    .addField(FieldDescriptor.scalar(1, "name", FieldDescriptor.Type.STRING))
    .addField(FieldDescriptor.scalar(2, "age", FieldDescriptor.Type.INT32))
    .addField(FieldDescriptor.repeated(3, "tags", FieldDescriptor.Type.STRING, false))
    .build();

var msg = new ProtoMessage()
    .setString(1, "Alice")
    .setVarint(2, 30)
    .setRepeated(3, List.of(
        FieldValue.BytesValue.fromString("engineer"),
        FieldValue.BytesValue.fromString("java")));

byte[] encoded = ProtobufCodec.encode(msg, descriptor);
ProtoMessage decoded = ProtobufCodec.decode(encoded, descriptor);
```

## Known Limitations

- No `.proto` file compilation (runtime descriptors only)
- No gRPC-web, no gRPC over HTTP/3
- No xDS load balancing
- No health checking protocol (grpc.health.v1)
- No reflection service (grpc.reflection.v1)
- No channelz
- Sequential calls per `GrpcClientService` instance (one active stream per call; the connection itself is persistent and multiplexed)
- `GrpcChannel` in authority-based (non-loopback) mode is a frame-level in-memory SIMULATION, not production I/O — it answers calls with an UNAVAILABLE trailer unless a paired in-memory server is fed it. The REAL socket client is `GrpcClientService` (service branch); the loopback `GrpcChannel` dispatches to an in-process `GrpcServer`

---

**Part of the [Lego Flow](../../README.md) framework.**

## Documentation

- [Architecture](doc/ARCHITECTURE.md) | [Requirements](doc/REQUIREMENTS.md) | [Compliance](doc/COMPLIANCE.md) | [Specifications](doc/specs/README.md)
- [Root README](../../README.md) | [Root Architecture](../../doc/ARCHITECTURE.md)
