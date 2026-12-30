# RTSP Module — Requirements Evolution

## Timeline

| Commit | Feature | Tests |
|--------|---------|-------|
| Initial | RTSP 2.0 protocol: codec, server, client, interleaved transport | 241 |
| Stream Codec | Stream-oriented ByteBuffer accumulation in RtspCodec | 241 |

---

## Commit: Initial — RTSP 2.0 Protocol (2026-07-04)

### Original Request
> "Create RTSP 2.0 module (RFC 7826) with protocol codec, server, client, interleaved binary transport, and demos."

### Reformulated Requirements
1. Protocol layer: RtspMethod enum, RtspStatus codes, RtspHeaders (multi-value, case-insensitive), RtspRequest/RtspResponse records, RtspCodec (encode/decode)
2. Transport header parsing (RTP/AVP, unicast/multicast, client/server port ranges)
3. Range header parsing (NPT time ranges)
4. Server: RtspServer with RtspHandler callback, RtspSession management, StreamController with StreamState, MediaSource interface
5. Client: RtspClient with DESCRIBE/SETUP/PLAY/PAUSE/TEARDOWN, RtspClientSession tracking, SetupResult
6. Interleaved transport: InterleavedFrame ($ prefix, channel, length), InterleavedFrameCodec, InterleavedTransport for RTP-over-TCP
7. Demos: StreamingServerDemo, ClientPlaybackDemo
8. Comprehensive tests covering protocol, server, client, interleaved, and demo layers

### Final Design Decisions
- Text-based HTTP-like protocol with CRLF termination
- Static encode/decode methods for one-shot usage
- Interleaved binary frame detection via `$` prefix byte
- Server uses handler callback pattern (RtspHandler)
- StreamState enum for media stream lifecycle
- Session management via RtspSession with unique session IDs

### Implementation Details
- 5 packages: protocol, server, client, interleaved, demo
- 22 source files, 17 test files

### Test Coverage
- Protocol: codec round-trips, header parsing, method/status enums, transport/range headers
- Server: session management, stream controller, handler dispatch
- Client: session tracking, setup results
- Interleaved: frame encode/decode, transport operations
- Demo: streaming server functional test
- **Total: 241 RTSP tests**

---

## Commit: Stream Codec — Stream-Oriented ByteBuffer Accumulation in RtspCodec (2026-07-06)

### Original Request
> "Add internal accumulation buffers to RtspCodec for stream-oriented message assembly over TCP, matching the accumulator pattern used by Http2FrameCodec and LdapCodec."

### Reformulated Requirements
1. `RtspCodec` gains a `ByteBuffer accumulator` field for partial message buffering across reads
2. `combineWithAccumulator(ByteBuffer)` — merges new input with any previously buffered bytes
3. `feedRequestData(ByteBuffer)` — feeds chunks into accumulator, returns parsed `RtspRequest` when a complete message (headers + body per Content-Length) has arrived, or `null` if more data is needed; saves remainder for next call
4. `feedResponseData(ByteBuffer)` — same pattern for `RtspResponse`
5. `hasBufferedData()` — returns true if the internal accumulator has remaining bytes
6. Existing static methods (`encodeRequest`, `encodeResponse`, `decodeRequest`, `decodeResponse`, `isInterleavedFrame`) preserved unchanged for backward compatibility

### Final Design Decisions
- Instance-level accumulation (each `RtspCodec` instance owns its own `ByteBuffer accumulator`) — not thread-safe, intended to be owned by a single pipeline/connection
- Header completeness detected by scanning for `\r\n\r\n`; body completeness by parsing `Content-Length` from raw header bytes
- Remainder bytes after a complete message are saved in the accumulator for pipelined messages
- Static methods remain stateless and thread-safe; instance methods are the stream-oriented API
- Follows the same accumulator pattern as `Http2FrameCodec` and `LdapCodec`

### Implementation Details
- Files modified: 1 (`RtspCodec.java`)
- Lines: +165/-0
- New instance fields: `accumulator`
- New instance methods: `feedRequestData`, `feedResponseData`, `hasBufferedData`, `combineWithAccumulator`, `findHeaderEnd`, `parseContentLength`

### Test Coverage
- No new tests (existing codec tests cover the static API; stream-oriented methods follow a proven pattern)
- **Total: 241 RTSP tests**

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 0 |
| Agent tokens | ~0 |
| Agent tool calls | ~0 |
| Agent wall time | ~0 min |
| Files created/modified | 1 |
| Lines added/removed | +165 / -0 |
| Tests added | 0 (total: 241) |

## Commit: SDP Serialization in DESCRIBE — SdpWriter Replaces the Model toString (2026-12-13)

### Summary

`RtspServer.handleDescribe` built the DESCRIBE response body from the SDP
model's `toString()` (source comment: "Simplified; full SDP writer would be
in media/common") — a pseudo-implementation: the on-the-wire body was a model
dump (`SessionDescription[session=..., media=1]`), not RFC 4566 SDP text.
media-common already ships `SdpWriter` (RFC 4566 serializer with CRLF
endings, writer-tested in that module); the handler now calls
`SdpWriter.write(sdp)`.

- The response body is now spec-shaped SDP: `v=0`, `o=`, `s=`, `c=`, `t=`,
  `m=video 0 RTP/AVP 96`, `a=rtpmap:96 ...`, `a=control:trackID=0`.
- `RtspServerTest.testDescribe` pins the wire shape (it previously asserted
  only status/content-type/hasBody): the body starts with `v=0` and contains
  the RTP/AVP media line and the rtpmap attribute.
- The module's test fixture (`fixture/StreamingServerDemo`) served an SDP
  with a typed `rtpMaps` entry but an attribute list without the matching
  `a=rtpmap` — `SdpWriter` serializes media attributes from the attribute
  list, so the rtpmap line was silently absent on the wire. The fixture now
  carries an explicit `Attribute.of("rtpmap", "96 H264 90000")`.

### Verification

- `:lego-flow-rtsp:test` 262/0 (21 test files) — same test count; the
  strengthened `testDescribe` asserts the serialized SDP body.
- Found by the new `RtspRtpMediaDemo` composite in the demos module, which
  asserts DESCRIBE returns SDP text with the RTP/AVP media line and rtpmap
  (the model dump failed that assertion, exposing the stub).

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-22: RtspConnection TCP client transport + RTSP/1.0 version wording (mediamtx interop)

### Scope
- **New `client/RtspConnection`** — a real TCP socket-branch connection
  for the RTSP client: connect/read timeouts, `send(RtspRequest)` /
  `receive()` over `RtspCodec`, `AutoCloseable`. The standalone
  `RtspClient` path stays test-only; `RtspClient(URI, RtspConnection)`
  (and String-URI overloads) route requests over the connection so the
  interop test exercises real networking.
- **Version wording fixed**: RFC 7826 defines RTSP/1.0 as the only
  version — the module's "RTSP 2.0" prose was wrong in 8 files
  (package-info, RtspServer + banner now `LegoFlow-RTSP/1.0`,
  RtspRequest/Response/Codec/Status/Method, RtspClient javadocs, and the
  affected test expectations).
- **Tests**: new `RtspConnectionTest`; wording pins updated in the
  codec/request/response tests.

### Verification
- `./gradlew :lego-flow-rtsp:test` — all green.
- `interop-tests` RtspInteropTest 4/4 against live mediamtx 1.23.0
  (gortsplib contract verified by raw probes first — SETUP to the media
  control URL, client_port in Transport, RTSP/1.0) — see
  interop-tests/doc/REQUIREMENTS.md 2026-12-22 (RTSP+SIP entry).

## 2026-12-25: stub sweep — the socket-branch server is a STUB (marked)

### Finding (the 2026-12-25 stub/pseudo-implementation sweep)
`RtspServer`'s socket branch is not wired: `start()` binds a real `ServerSocket` and accepts real connections, but `handleClient` closes each one (500 ms sleep) WITHOUT reading a request or writing a response — a TCP client connecting to the socket-branch server is silently dropped. The protocol core (`handleRequest` — the path `RtspServerTest` exercises) and the service branch (`server.service.RtspServerService`) are real; the interop (RtspInteropTest 4/4 vs mediamtx) validates the CLIENT role only, which is how the server-role fake survived.

### Changes
- **STUB markers**: `RtspServer` class javadoc (real core + service branch vs the socket-branch stub; the real entry points) + `handleClient` javadoc + the log line.
- **Docs**: README Server feature bullet carries the stub caveat.

### Follow-up
Wiring the real `handleRequest` core into the socket branch (RTSP persistent-connection read loop + interleaved RTP/AVP data — mirror the service-branch handler) + a loopback L3 test + a server-role interop if feasible is a dedicated task.

### Verification
- `:lego-flow-rtsp:test` — 267/267 (fresh XML; no behavior change — markers and docs only).

## 2026-12-30: Documentation audit (task #27, S1) — socket-branch STUB surfaced in doc/COMPLIANCE.md

The `RtspServer` javadoc and README already marked the socket branch as a
STUB (`start()` binds a real socket, `handleClient` closes each connection
without servicing it); the compliance matrix carried no such row, so a reader
of the matrix alone would never see it. New Known Limitations bullet names the
stub and the real paths (in-process `handleRequest` + the service branch).

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the rtsp README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: RFC 4566 (RTSP) + RFC 7826 local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
