# HTTP/2 Module — Architecture

## Module Purpose

The http2 module provides a complete HTTP/2 implementation (RFC 7540 / RFC 9113) for the Lego Flow framework. It builds on the blocks DP/DF model and the service lifecycle framework, and extends the http module's feature system. Its central goal is transparent HTTP/2 support: existing `HttpRouter` handlers and `HttpResponse` builders require no modification.

## Layer Overview

```mermaid
graph TD
    L1["Http2Server / Http2Client<br/>(entry points, connection accept)"]
    L2["Http2Connection<br/>(frame processing, settings negotiation, GOAWAY)"]
    L3a["Http2StreamManager<br/>(stream lifecycle, state machine)"]
    L3b["Http2FlowControl<br/>(connection + stream windows,<br/>WINDOW_UPDATE emission)"]
    L4["Http2ServerHandler<br/>(functional callback: stream + request → response)"]
    L5["Http2RequestAdapter<br/>(pseudo-header → HttpRequest → HttpRouter<br/>→ response → HEADERS + DATA frames)"]
    L6["HpackEncoder / HpackDecoder<br/>(static table, dynamic table, Huffman codec)"]
    L7["Http2FrameCodec / Http2Frame<br/>(binary framing, all 10 frame types)"]

    L1 --> L2
    L2 --> L3a
    L2 --> L3b
    L3a --> L4
    L3b --> L4
    L4 --> L5
    L5 --> L6
    L6 --> L7
```

## Key Abstractions

### Http2Frame / Http2FrameCodec

`Http2Frame` is an immutable value type carrying: length (24-bit), type (`Http2FrameType`), flags (`Http2Flags`), stream identifier (31-bit), and payload bytes. `Http2FrameCodec` reads frames from a `ByteBuffer` and writes them back. The codec has no transport dependency and is tested in isolation.

`Http2FrameType` enumerates the 10 frame types. `Http2ErrorCode` enumerates all RFC 7540 §7 error codes. `Http2Flags` provides named flag accessors (END_STREAM, END_HEADERS, PADDED, PRIORITY, ACK).

### HpackEncoder / HpackDecoder

Implements RFC 7541 header compression. Shared singleton `HpackStaticTable` (61 entries). Per-connection `HpackDynamicTable` maintains a FIFO with byte-size accounting; on overflow, entries are evicted from the oldest end. `HpackHuffman` encodes and decodes using the RFC 7541 Appendix C code table (257 symbols). The encoder uses indexed representation for static-table hits, literal-with-incremental-indexing for new headers, and never-indexed for sensitive headers (e.g., Authorization, Cookie).

### Http2Stream / Http2StreamState / Http2StreamManager

`Http2Stream` holds stream state, flow control windows, headers, and priority-tree fields (RFC 7540 §5.3). `Http2StreamState` is an enum covering the RFC 7540 §5.1 states. Transitions are validated by `canTransitionTo()`; illegal transitions throw `IllegalStateException`.

`Http2StreamManager` owns all streams for a connection. It enforces:
- SETTINGS_MAX_CONCURRENT_STREAMS (default 100)
- Odd stream IDs for client-initiated streams, even for server push
- Monotonically increasing stream IDs

### Http2FlowControl

Tracks two windows: connection-level (shared across all streams) and per-stream. Both start at SETTINGS_INITIAL_WINDOW_SIZE (default 65535). When a DATA frame is consumed, the corresponding windows decrement and WINDOW_UPDATE frames are emitted for the connection and the stream. SETTINGS frames may update the initial window size, which adjusts all open streams.

### Http2Connection

Processes frames for a single HTTP/2 connection. `processFrame(frame)` routes each frame by type:

- SETTINGS → update local settings, send SETTINGS ACK
- HEADERS / CONTINUATION → accumulate header block, decode via HPACK, dispatch stream
- DATA → deliver to stream, trigger flow control
- WINDOW_UPDATE → update sender's window, unblock pending DATA sends
- PING → send PONG
- GOAWAY → initiate graceful shutdown
- RST_STREAM → terminate named stream

Frames produced by processing are aggregated into the `outFrames` list returned by `processFrame`, so a single call returns every frame the caller must write.

### Http2ServerHandler / Http2RequestAdapter

`Http2ServerHandler` is a functional interface (`(Http2Stream, HttpRequest) -> HttpResponse`) for custom request handling. In `Http2Server.handleRequest(connection, stream)`, `Http2RequestAdapter` bridges the HTTP/2 stream to the HTTP message world:

1. `adapt(stream)` extracts pseudo-headers (`:method`, `:path`, `:authority`, `:scheme`) and constructs a standard `HttpRequest`
2. `HttpRouter.dispatch(ctx, request)` produces the `HttpResponse`
3. `adaptResponseHeaders(response)` encodes the `:status` pseudo-header and response headers
4. The body is emitted as DATA frames (sized to SETTINGS_MAX_FRAME_SIZE) with END_STREAM on the last one

### Http2Feature / Http2UpgradeHandler

`Http2Feature` implements `HttpFeature` with category `HttpFeatureCategory.HTTP2` and registers itself with the feature registry (composed into feature sets via `Http2Profiles`). `Http2UpgradeHandler` inspects incoming requests for `Upgrade: h2c`, `Connection: Upgrade`, and `HTTP2-Settings` headers. On match it performs the RFC 7540 §3.2 upgrade sequence (`upgradeToH2c(request)`) and returns the new `Http2Connection`.

## Data Flow — HTTP/2 Request Lifecycle

### Server-Side (TLS)

```mermaid
graph TD
    TCP1["TCP bytes"] --> SSL1["DF&lt;ByteBuffer&gt; — SslFilter<br/>(optional, for h2 over TLS)"]
    SSL1 --> ReadLoop["transport adapter (PipelineHttp2Transport)"]
    ReadLoop --> Decode["Http2FrameCodec.decode(bytes) → Http2Frame"]
    Decode --> Route["Http2Connection.processFrame(frame) — route by frame type"]
    Route --> HPACK["HEADERS frame:<br/>HpackDecoder.decode(headerBlock) → header list"]
    HPACK --> Dispatch["Http2Server.handleRequest(connection, stream)"]
    Dispatch --> Req["Http2RequestAdapter.adapt(stream) → HttpRequest (from pseudo-headers)"]
    Req --> Router["HttpRouter.dispatch(ctx, request) → HttpResponse"]
    Router --> EncH["HEADERS frame with :status pseudo-header"]
    EncH --> EncD["DATA frames (body, END_STREAM on last)"]
    EncD --> FC["Flow control check"]
    FC --> SSL2["DF&lt;ByteBuffer&gt; — SslFilter (optional)"]
    SSL2 --> TCP2["TCP bytes"]
```

### H2c Upgrade Flow

```mermaid
graph TD
    A["HTTP/1.1 request with Upgrade: h2c"] --> B["Http2UpgradeHandler detects upgrade headers"]
    B --> C["Sends 101 Switching Protocols"]
    C --> D["Decodes HTTP2-Settings from Base64url"]
    D --> E["Sends server connection preface (SETTINGS frame)"]
    E --> F["Creates a new Http2Connection (server mode)"]
    F --> G["Http2Connection validates client preface (24-byte magic)"]
    G --> H["Normal HTTP/2 frame processing begins"]
```

### Service Branch (h2c over the manager datapath)

The service branch (`Http2ServerService` / `Http2ServerChannelHandler` / `Http2ClientService`) runs the SAME protocol core (`Http2Connection`, `Http2FrameCodec`, `Http2RequestAdapter`, `Http2Server.responseFrames`) over the manager-driven `PipelineHttp2Transport` — only the byte source/sink differs (the "both branches, one core" shape). The deliberate HTTP/2 divergence from the HTTP/1.1 service branch: the connection is PERSISTENT and multiplexed.

- **Server**: one `PipelineHttp2Transport` + `Http2Connection` per accepted channel, served by a long-lived per-connection virtual-thread frame loop. The loop runs until EOF/service-stop; a quiet read slice on a live multiplexed connection is normal (continue — the 90 s per-slice budget is a hang detector, not an exchange deadline). The session is created idempotently (`computeIfAbsent`) from BOTH `onConnect` and the first `onRead` (the manager's accept path is not ordered with the first read — a fast client's preface must be buffered, not dropped). A request dispatches when its stream reaches `HALF_CLOSED_REMOTE` (bodyless HEADERS-END_STREAM and body DATA-END_STREAM alike), guarded by a per-session dispatched set. Teardown is flush-before-close: GOAWAY (while the ring/queue is still open) → flush → close.
- **Client**: ONE persistent connection established in `connect()` (the full client preface — 24-byte magic + first SETTINGS — written there); `send()` writes the request frames and then reads + feeds ALL frames through `Http2Connection.processFrame` (auto SETTINGS-ACK / PING-ACK / WINDOW_UPDATE), returning on the active stream's END_STREAM; RST_STREAM on the active stream fails the exchange.

```mermaid
graph TD
    subgraph Server["Http2ServerChannelHandler — one per accepted channel"]
        A["PipelineHttp2Transport<br/>(8 KB ring, grows on demand)"] --> B["feed: 24-byte preface, then<br/>Http2FrameCodec.decode(streaming)"]
        B --> C["Http2Connection.processFrame<br/>(auto ACKs / WINDOW_UPDATE)"]
        C --> D["stream HALF_CLOSED_REMOTE?<br/>→ dispatch (per-session set)"]
        D --> E["Http2RequestAdapter.adapt → HttpRequest"]
        E --> F["HttpRequestHandler → HttpResponse"]
        F --> G["Http2Server.responseFrames<br/>(HEADERS + DATA, shared static)"]
        G --> A
    end
    subgraph Client["Http2ClientService — one persistent connection"]
        H["connect(): TCP + preface<br/>(magic + first SETTINGS)"] --> I["send(): request frames"]
        I --> J["read loop: ALL frames →<br/>Http2Connection.processFrame"]
        J --> K["active stream END_STREAM →<br/>buildResponse"]
    end
```

## Thread Safety Model

- **Frame processing**: `Http2Connection.processFrame` is driven by the transport thread (NIO selector via the transport adapter); one call processes one frame and returns the frames to write
- **Dynamic table**: `HpackDynamicTable` is per-connection and accessed from the single processing thread
- **Flow control counters**: `Http2FlowControl` uses `AtomicInteger` for window values, allowing lock-free updates from the processing thread
- **Service branch single writer**: in the server handler only the per-connection loop vthread calls `transport.send` for that channel (the selector thread only drains the outbound queue in `onWrite`); the loop starts exactly once per session (a CAS guards the double start from the un-ordered `onConnect`/first-`onRead` creation)

## Extension Points

- **Push**: enable via `Http2Config.enablePush(true)`; PUSH_PROMISE frames are produced by `Http2Server.handlePushPromise`
- **Frame listeners**: `Http2Connection.addFrameListener(Consumer<Http2Frame>)` observes every processed frame
- **Settings customization**: `Http2Config` fluent setters override any default (initial window size, max concurrent streams, max frame size, header list size, header table size, push, port, host)
- **Feature composition**: add `new Http2Feature()` to any `HttpFeatureSet` (or use `Http2Profiles`) to enable HTTP/2 on an existing HTTP/1.1 server

## Related Documentation

- [Module README](../README.md) | [Requirements](REQUIREMENTS.md) | [Compliance](COMPLIANCE.md)
- [Root Architecture](../../../doc/ARCHITECTURE.md) | [Root README](../../../README.md)
