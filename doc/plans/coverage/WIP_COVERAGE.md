# Coverage Variance — Working State

**Single source of truth** for raising all modules' actual coverage above 82 %
and eliminating the run-to-run measurement variance that flipped the CI
Coverage Gate. Decisions and measurements land here first; module docs and
`doc/REQUIREMENTS.md` are updated in the same commit as each step.

Status legend: ⬜ open · 🟦 in progress · ✅ done · ⛔ blocked

## Context

CI run **135790202944** (2026-12-18) failed the Coverage Gate:
`:lego-flow-service 80.8 % < floor 81 %`. The previous run
**135283030509** on byte-identical code passed with `service 81.2 %`.

Owner directive: **raise ACTUAL coverage for all modules to above 82 %**
while keeping the 80 % threshold, and make the non-determinism
**mentioned and trackable**.

Agreed solution (owner, 2026-12-18): the fix is **deterministic tests that
exercise the code branches which flip under timing in the E2E tests** —
added in separate test classes — so the covered-line set is stable
regardless of which branch a timing-dependent E2E run happens to take.
That removes the variance at the source (rather than only accounting for
it in the floor), and the same/added tests lift every module above 82 %.

## Verified findings (previous session + this one)

1. **The instrument is deterministic locally.** Four from-scratch runs of
   the `service` suite: **80.8224 % (2221/2748) every time**. The
   transport-eval inclusion/exclusion does not move the number.
2. **The variance is real on CI, with byte-identical code** (runs
   135283030509 → 135790202944):

   | module | ok run | fail run | Δ |
   |---|---|---|---|
   | service | 81.2 | 80.8 | −0.4 (≈ 11 lines) — the flip |
   | stomp | 83.3 | 82.0 | −1.3 |
   | xmpp | 81.8 | 82.1 | +0.3 |
   | upnp | 81.9 | 81.7 | −0.2 |
   | snmp | 85.1 | 84.9 | −0.2 |
   | coap | 80.6 | 80.7 | +0.1 |

3. **Mechanism — structural, not incidental.** Real-socket E2E tests with
   wall-clock deadlines (`soTimeout`, `latch.await(n, unit)`,
   `Thread.sleep` markers; e.g. 16 sleep sites + 8 E2E files in
   `service`). Under CI load a read that finishes in 50 ms on an idle box
   crosses the TIMEOUT branch instead of the SUCCESS branch — the
   covered-line set shifts. D-41 already logged a 2-line variance for
   telnet-gateway; modules with more timing surface move more.
4. **The floor pin is a zero-headroom ratchet.** The `coverageFloors`
   entries were set from D-41 measurements on the `cleanup-protocols`
   branch (e.g. `service` floor 0.81 ← "81.6 %"); on `optimize-protocols`
   (opt_2 changed `service` code) the module measures 80.8–81.2 %, so any
   timing noise crosses the line. Seven modules sit within 0.4 % of their
   floor: service (−0.2, the failure), graphql (+0.1), rtsp (+0.1),
   acl (+0.1), ssh (+0.2), ldap (+0.2), imap (+0.4).
5. **The "javadoc-only change caused it" hypothesis is a red herring.**
   The commits between the two runs touched `service/` in 8 `.md` files
   and 0 `.java` files. (Commit 10678d57 did rewrite a `package`
   declaration in `messaging/mqtt`'s package-info — no executable
   bytecode, cannot move a LINE counter.)
6. **service known uncovered hotspots** (local report, previous session):
   `SelectableChannelManager` 219/361 lines (60.7 %); largest missed
   methods: `dispatchKey` (30), `registerServerChannel` (16), `close`
   (16), `updateChannelOps` (9). `SelectableChannelManagerTest` itself is
   deterministic (zero timing markers) — the variance comes from other
   E2E classes, so the pin tests belong in separate classes.

## Worklist — the 14 modules ≤ 82.2 % (fail-run numbers)

Target per module: **measured > 82 % with ≥ ~0.5 % headroom above the
observed variance band** (i.e. land ≈ 82.5–83 %+ where the gap is large).

| # | module | CI measured | floor | Δ ok→fail | lift needed (≈) | status |
|---|--------|-------------|-------|-----------|-----------------|--------|
| 1 | iot/coap | 80.7 | 80 | +0.1 | +1.3 | ✅ 87.29 local |
| 2 | service | 80.8 | 81 | −0.4 | +1.2 | ✅ 83.15 local |
| 3 | auth/http-auth/spnego | 81.0 | 80 | 0 | +1.0 | ✅ 84.13 local |
| 4 | network/ssh | 81.2 | 81 | 0 | +0.8 | ✅ 83.29 |
| 5 | web/http2 | 81.5 | 80 | 0 | +0.5 | ✅ 88.43 local |
| 6 | database/mysql | 81.7 | 80 | 0 | +0.3 | ✅ 85.31 local |
| 7 | iot/upnp | 81.7 | 81 | −0.2 | +0.3 | ✅ 84.22 local (baseline lift absorbs the E2E band) |
| 8 | messaging/wamp | 81.8 | 80 | 0 | +0.2 | ✅ 85.15 local |
| 9 | web/http3 | 81.9 | 80 | 0 | +0.1 | ✅ 89.32 local |
| 10 | messaging/stomp | 82.0 | 80 | −1.3 | pin + ≥ +0.5 | ✅ 86.63 local |
| 11 | rpc/graphql | 82.1 | 82 | 0 | pin + ≥ +0.4 | ✅ 85.51 local |
| 12 | messaging/mqtt | 82.1 | 80 | 0 | ≥ +0.4 | ✅ 83.37 local |
| 13 | messaging/xmpp | 82.1 | 80 | +0.3 (81.8 in ok run) | ≥ +0.4 | ✅ 85.11 local |
| 14 | network/terminals/terminals-base | 82.2 | 80 | 0 (stable) | ≥ +0.3 | ✅ 95.03 local |

Also watched (not below 82 %, thin floor headroom): media/rtsp (85.1 vs
85), acl (89.1 vs 89), network/ldap (85.2 vs 85), email/imap (92.4 vs 92).

## Plan

1. **Measure** — one local coverage run for all 14 modules
   (`-PenableCoverage=true`, execs deleted first) → per-class missed-line
   data. (Local ≡ gate code path; the transport-eval difference is
   measured negligible for service.)
2. **Per module (in lift order, #2 service first — the failure):**
   - Identify the timing-flipping branches in the module's E2E tests
     (success vs timeout arms, latch-expiry arms, deadline-poll catches).
   - Write **deterministic pin tests in separate test classes** that
     exercise BOTH arms unconditionally (expired-deadline injection,
     closed/stalled peers, guaranteed-elapse budgets) — these pin the
     variance lines.
   - Write the remaining tests to lift the module above 82 % + headroom
     (uncovered production branches, per the per-class report).
   - Re-run the module suite + its coverage report; record the before/
     after in the log below.
3. **Floors** — after the measurements: re-derive any floor that still
   has zero/negative headroom as `floor5(measured − variance margin)` in
   `build.gradle.kts` `coverageFloors` (the pin tests shrink the margin
   needed); keep the 80 % default.
4. **Document the non-determinism** (owner: "mentioned and trackable"):
   root AGENTS.md CI-policy bullet (the variance mechanism + the pin-test
   convention + how a gate flip is diagnosed), per-module doc/
   REQUIREMENTS.md entries, module doc/ARCHITECTURE.md notes where a pin
   class lives.
5. **Verify** — full local gate run (`-PenableCoverage=true
   jacocoCoverageGate`) green with all 14 above 82 %; `./gradlew test`
   green; commit per CLAUDE.md (NO push).

## Execution log (append-only, newest last)

- 2026-12-18 — ledger created; both CI runs decompressed to
  /tmp/cov-logs/{fail,ok}; per-module tables extracted (Context, finding 2);
  exec files of the 14 modules deleted; local measurement run started
  (14 `:test` + 14 `:jacocoTestReport` tasks, `-PenableCoverage=true`).
- 2026-12-18 — local baseline measured (fresh from-scratch run, all 14
  modules): service 80.75 (2219/2748), coap 80.70 (1225/1518), spnego 80.95
  (51/63), ssh 81.42 (4596/5645), http2 81.53 (958/1175), mysql 81.85
  (2435/2975), upnp 82.61 (3481/4214), wamp 81.79 (1410/1724), http3 81.89
  (1764/2154), stomp 85.11 (1286/1511), graphql 82.08 (2084/2539), mqtt
  82.15 (1813/2207), xmpp 82.09 (1797/2189), terminals-base 82.19 (794/966).
  Confirms the variance bands: stomp local 85.11 vs CI 82.0 (+3.1), upnp
  local 82.61 vs CI 81.7 (+0.9) — the E2E timing branches swing.
- 2026-12-18 — OWNER REFINEMENT: do NOT grow the test count; fix the
  existing tests so they are deterministic (both arms covered regardless of
  timing); add a new test only where the branch has zero existing coverage.
- 2026-12-18 — **service ✅**: per-class hotspots (SelectableChannelManager
  142 missed, ServiceGroup 72, PassThroughConnection 55, SslByteFilter 38,
  PipelineByteTransport 32, UdpChannelManager 22). New deterministic classes
  (12 tests): `SelectableChannelManagerServerChannelTest` (5 — the
  registerServerChannel/accept/EOF/unregister lifecycle + updateChannelOps +
  closed-channel register rollback; registerServerChannel was 16/0 in the
  module — only other modules' E2E ever drive it),
  `SelectableChannelManagerErrorBranchTest` (5 — connect-refusal DISCONNECT
  arm, RST read-error arm (handler consumes so the backpressure gate allows
  the re-read that throws), writable-cycle backpressure retry, the
  ClosedSelectorException loop-exit arm, the UDP unregister arm),
  `SelectableChannelManagerTeardownTest` (2 — manager close() with
  registered-but-ununregistered auxiliary + auxiliary-server channels, the
  loops the existing auxiliary suite never executed). Result: 487/0 (was
  475), coverage 80.75% → **83.15%** (+66 lines). Gotchas pinned:
  `TcpDataChannel.isOpen()` requires `isConnected()`; non-blocking
  `connect()` returns false (pending) on this platform and a single
  `finishConnect()` may not complete it → connect in blocking mode, then
  `configureBlocking(false)`; `register()` on a CLOSED selector throws
  ClosedSelectorException (RuntimeException, NOT caught by the
  `catch (IOException)` rollback — documented, not chased; the rollback arm
  is pinned via a closed SOCKET channel instead).
- 2026-12-18 — **terminals-base ✅**: 82.19% (794/966) → **95.03%**
  (918/966) with 14 new test methods added to three EXISTING classes (no new
  files — the owner "don't grow the test count" refinement). The hotspots were
  all zero-coverage pure-logic branches the per-class suites never drove:
  `EscapeParserTest` +5 (DCS/APC/PM strings; ESC # hash + ESC ( / ESC )
  charset; CSI leading-separator / intermediate-byte / ESC-in-CSI /
  unknown-byte-in-CSI edges; string-state control-discard + ST-abandonment
  with the deferred-termination semantics: an abandoned string stays buffered
  until a later ST flushes it), `AbstractTerminalTest` +9 (ESC D/M/E/H
  single-byte, ESC no-ops, SO/SI, TBC modes 0/1/2/3 via the tabStops() seam,
  SS2/SS3, the output()/readOutput()/hasOutput() buffer incl.
  reset()-clearing), `DisplayModelTest` +6 (eraseDisplay modes 1+2,
  cursorHome ± origin mode, eraseLine modes 0+1). Per-class after:
  EscapeParser 100%, AbstractTerminal 94.9%, DisplayModel 96.9%. Gotchas
  pinned: (1) an Edit embedding a raw control byte writes a literal control
  character into the .java source — the new feeds were normalized to `\uXXXX`
  escapes; (2) a one-character feed typo (`ESC [ H` CUP instead of `ESC H`
  HTS) silently routes the byte through the CSI arm — confirmed with a
  standalone javac+java repro inside the target package before trusting the
  suite.
- 2026-12-18 — **coap ✅**: 80.70% (1225/1518) → **87.29%** (1325/1518)
  with 11 new test methods in FOUR existing classes (no new files):
  `BlockTransferTest` +7 (the whole zero-coverage `BlockTransfer` utility —
  splitPayload full/partial/empty, getBlockPayload middle/last/out-of-range,
  assembleBlocks with Block2 + Block1 in shuffled order, empty-list IAE,
  hasBlock1/2 + getBlock1/2 both arms), `CoapOptionTest` +2 (the 8
  remaining factory methods uriHost/uriPort/locationQuery/proxyUri/
  proxyScheme/ifMatch/size1/size2 + equals/hashCode/toString contract),
  `CoapClientTest` +2 (CoapResponse getContentFormat/getETag/getLocationPath
  present + absent arms; the postAsync/putAsync/deleteAsync wrappers the
  sync-only suite never called), `CoapResourceTest` +3 (default
  handlePost/handlePut/handleDelete, children() + toString(), CoapExchange
  getSource/getRequestOptions/getQueryParameters ± query options + the two
  payload respond overloads). All pure logic — no sockets, no timing,
  covered-line set identical on every run. CoapDiscovery (79/0, real-socket
  one-shot multicast probe) deliberately left: not in the module's E2E path
  (CoapServiceBranchE2E uses the sink seam), so it carries no variance risk
  and the 87 % margin makes it unnecessary.
- 2026-12-18 — **ssh ✅**: 81.42% (4596/5645) → **83.29%** (4702/5645,
  +106 lines) with ONE new E2E class `SshServiceEndToEndTest` (2 tests — the
  first test that drives the legacy `SshService` service branch: full
  handshake + password auth + raw channel open/exec round trip through the
  production `SelectableChannelManager` selector against an in-process
  `SshServer`, plus the pre-connect branch suite). No production code
  changed (owner warning: the frozen F1–F13 registry stays untouched — and
  the diagnosis confirmed there is NO production defect to report, see
  below). Multi-hour diagnosis of a deterministic 30 s pump starvation:
  (a) `jstack` on this JDK 25/macOS does NOT list virtual threads (verified
  with a parked-vthread probe) — earlier "server/event-loop threads
  vanished" evidence was void; (b) slf4j-simple debug + netstat Recv-Q/
  Send-Q polling + `connectionCount()` polling proved the server processed
  everything correctly (`Opened channel 0`, `Channel request: type=exec`,
  data sent; kernel queues 0/0; the server's logged `Unexpected end of
  stream` was the teardown FIN at t+40 s, not an early death); (c) the real
  root cause was in the NEW TEST's 94-packet parse: the layout is
  [1B type][4B channel][4B length][data] but the lambda ran `getInt()` at
  position 0 and `readBinary` at position 4 — misaligned length ≈ 6.3 MB →
  the handler threw on the first CHANNEL_DATA, `convertToOutput` stashed it
  as `ssh.error` (later overwritten by the 10 s timeouts), `dataReady`
  never fired. Fix: `pb.position(1)` before the channel int. The pump was
  also reshaped to the deterministic drain: each 250 ms latch cycle drains
  every buffered packet (`while (peek() > 0) consume`), so the response
  burst is consumed in one pass and the E2E completes in ~0.3 s (30 s
  deadline / 90 s @Timeout backstop retained per the D-38 scale). Suite:
  942 tests / 0 failures / 33 assumption-skipped.
- 2026-12-18 — **http3 ✅**: 81.89% (1764/2154) → **89.32%** (1924/2154,
  +160 lines) with 34 new test methods + 1 new class (`Http3ErrorCodeTest`,
  incl. the 20-case parameterized enum test) + 1 new helper (`Http3TestSsl`):
  QuicTlsEngine +4 (the FULL two-engine TLS 1.3 handshake in-memory — ALPN h3
  negotiated; after-close contract: beginHandshake throws QuicTlsException,
  produce/consume are no-throw no-ops), InMemoryHttp3Transport +3 (the createPair
  pair was 11/0), Http3FrameCodec +4 (filter() both modes, cross-chunk
  accumulator, truncated-payload IAE → now 59/59), QuicPacketCodec +11
  (filter() both modes, null-payload stream frame, 2/3/4-byte PN arms,
  hand-crafted long headers with 4- and 12-byte DCIDs → 179/184),
  QuicLossDetection +2 (RTT smoothing w/ ack-delay subtraction; RFC 9002
  §6.1.2 time-threshold loss — needs two RTT samples + a packet ≤ largestAcked
  aged past 9/8·max(smoothed,latest) ≈ 14 ms after two ≥15 ms samples),
  QpackDecoder +6 (dynamic name reference + duplicate, header-block field-line
  arms, RIC fallback at encoded ≥ 2×maxEntries). Two drafted tests DROPPED
  after code verification: "unknown instruction skip" (all five instruction
  prefixes cover every byte — dead else) and "drain non-empty" (the drain
  buffer is never appended to — unreachable non-empty branch). Both flagged
  in the module REQUIREMENTS entry as deletion candidates. Test-side gotchas
  (all fixed in the tests, zero production changes): JDK 25 `KeyStore` removed
  `setKey(String,Key,Certificate[])` (→ `setKeyEntry`), `X509ExtendedTrustManager`
  needs the `java.net.Socket` overloads, the 4-byte PN arm truncates to 32 bits,
  long-header first byte 0x80|0x40|type<<4|(pnLen-1) (INITIAL=0xC0; 0xF0 is
  0-RTT), QPACK 8-bit-prefix varint saturates at 255 → 300 = 0xFF,0x2D, a
  mistyped `0xCAFEBABEL` literal (extra A → 9 hex digits). Suite: 405 tests /
  0 failures (badge 353 → 405). Baseline reconciliation: the stale 79.37%
  (1500/1890) local report was a FROM-CACHE artifact; 2154 total lines matches
  the ledger baseline, so 89.32% is measured on the real suite.
- 2026-12-19 — **graphql ✅**: 82.08% (2084/2539) → **85.51%** (2171/2539,
  +87 lines) with 14 new test methods in FOUR existing classes (the module is
  pure in-memory logic — no E2E timing surface, CI Δ was 0 — so this is a
  plain lift, no pinning needed): SchemaTypesTest +3 (every ScalarType
  serialize/parseLiteral arm incl. out-of-range Long, the STRING/ID literal
  lambdas, equals/hashCode), ExecutionEngineTest +2 (DataFetchingEnvironment
  all accessors + null-map arms; SubscriptionPublisher full lifecycle incl.
  Flow.Subscriber arm), GraphQLLanguageTest +4 (Field/OperationDefinition
  toString arms, GraphQLSyntaxException accessors + cause ctor,
  Value.ObjectValue.toJava/toString), GraphQLHttpHandlerTest +5 (the handler
  was SMOKE-TESTED ONLY — 58% with the success path unexecuted: POST JSON
  ± variables, POST application/graphql, GET ± URL-encoded variables, and
  the 500 arm via a ClassCastException from a non-string query). 334/0.
  Gotchas: AssertJ `assertThat` on a generic `<T> T` accessor is AMBIGUOUS
  (IntPredicate/Predicate overloads) — cast to Object/typed first;
  ConcurrentLinkedQueue is java.util.concurrent (not covered by java.util.*).
  Remaining hotspots (deliberately untouched at 85.5%): SchemaParser 96,
  IntrospectionResolver 61, ExecutionEngine 58 — no longer needed for the
  floor target.
- 2026-12-19 — **http2 ✅**: 81.53% (958/1175) → **88.43%** (1039/1175,
  +81 lines). `Http2Client` was a zero-coverage pure frame builder (no
  transport: connect/sendRequest→List<Http2Frame>/buildResponse) → NEW
  `Http2ClientTest` (7 tests: settings via Http2Config, hop-by-hop header
  filtering Host→`:authority`, HPACK-decoded pseudo-headers, HALF_CLOSED_LOCAL
  after body-less GET, DATA chunking with END_STREAM on the last frame,
  response reconstruction, missing-`:status` rejection), + 1 pair test on the
  http2-specific `InMemoryHttp2Transport.createPair()` (also zero-coverage).
  230/0 (badge 222 → 230). Gotcha: `Http2Config.maxFrameSize` validates
  16384..16777215 (RFC 7540) — the chunking test runs the legal minimum with
  a 40000-byte body → 1 HEADERS + 3 DATA (16384/16384/7232).
- 2026-12-19 — **mysql ✅**: 81.85% (2435/2975) → **85.31%** (2538/2975,
  +103 lines) with 9 new methods in FOUR EXISTING classes (all pure protocol
  logic — no E2E timing surface): MysqlPacketTest +3 (the >16MB chunked
  framing: writeTo stream chunking + seq wrap, exact-multiple empty-terminator
  arm, encode() concatenation, readFullFrom reassembly), MysqlCodecTest +3
  (commandName 9 untested switch arms; the two non-lenenc handshake auth arms
  — SECURE_CONNECTION 1-byte-length + legacy raw), ResultSetWriterTest +2
  (every numeric ColumnType arm of binary-row encode/decode + null-bitmap arm),
  InMemoryDatabaseTest +1 (Table selectWhere/update/updateAll/deleteWhere/
  deleteAll/rowCount). 365/0 (badge 356 → 365). Gotchas: AssertJ
  `containsExactly(List)` does not compile (varargs) → `isEqualTo`; the legacy
  handshake DECODE arm retains the encoder's null-terminator byte (pre-4.1
  asymmetry — pinned in the test, recorded in the module REQUIREMENTS,
  production left as-is).
- 2026-12-19 — **wamp ✅**: 81.79% (1410/1724) → **85.15%** (1468/1724,
  +58 lines) with 2 new methods in the existing WampSerializerTest (all pure
  text-serializer/JSON-parser logic): round-trips for the 5 untested message
  arms (Error/Unsubscribe/Unsubscribed/Unregister/Unregistered) and the JSON
  parser value arms (every parseString escape arm incl. the unknown-escape
  default, parseNumber decimal/exponent/signed-exponent, parseBoolean,
  parseNull — via direct deserialize + a serialize round-trip). 281/0 (badge
  279 → 281). Gotchas: `quote()` does not escape control chars (raw \n
  round-trips verbatim — escapes must come from hand-crafted JSON), and Java
  `\/` is an invalid string escape (JSON `\/` is written `\\/`).
- 2026-12-19 — **mqtt ✅**: 82.15% (1813/2207) → **83.37%** (1840/2207,
  +27 lines) with 3 new methods in the existing MqttCodecTest (all pure
  codec/stream logic): UnsubAck round-trip (V5_0 per-topic reason codes +
  3.1.1 packet-id-only arms), Auth round-trip (MQTT 5.0-only packet), and the
  full `decodeAll` stream path (multi-packet read, < 2-byte break arm,
  BufferUnderflow partial catch arm, accumulator recombine + hasBufferedData
  lifecycle). 366/0 (badge 363 → 366). Gotchas: decodeAll inputs must be
  FLIPPED (codec reads remaining()); sequential streaming halves must be
  copied by absolute index — reads through duplicate() never advance the
  original, silently duplicating byte 0; `four.put(fresh, 1, 4)` does not
  compile (ByteBuffer→byte[] overload) → absolute `fresh.get(i)` loop.
- 2026-12-19 — **xmpp ✅**: 82.09% (1797/2189) → **85.11%** (1863/2189,
  +66 lines) with 6 new methods in TWO NEW classes (both production classes
  had ZERO existing coverage → new classes justified): core/StanzaErrorTest
  (RFC 6120 StanzaError + ErrorType/ErrorCondition enums never exercised —
  toXml ± text, full type×condition sweep executing every enum constant +
  pinning the conditionToElement naming, null validation) and
  iot/sensor/SensorDataRequestTest (XEP-0323 request record — toXml all
  optional fields + bare self-closing form, null→empty/defensive-copy
  fieldNames arms, from/nodeId validation). 292/0 (badge 284 → 292).
- 2026-12-19 — **upnp ✅**: 82.61% (3482/4215) → **84.22%** (3549/4214,
  +68 lines) with 20 new methods across FOUR existing classes (wide variance
  band 81.7–82.6 — the SSdp E2E classes cover lines that exist only in
  good-multicast runs; the fix per Flake-Fix Discipline is to lift the
  baseline with deterministic tests so the E2E variance stops approaching the
  floor): DeviceDescriptionTest +7 (parse error arms, friendlyName fallback,
  service/icon skip arms, embedded-device parse+skip, no-namespace fallback),
  SoapMessageTest +9 (namespace-fallback arms incl. findSoapBody local-name,
  rejections, fault parsing ± UPnP detail, standalone parseFault),
  DidlLiteParserTest +3 (serializeItem entry, res-attribute skip arms,
  no-namespace item fallback), DlnaHeadersTest +1 (DlnaFlags varargs/
  round-trip/bitMask/interactiveFlags + invalid inputs). 549/0 (badge 529 →
  549). Good-run baseline +1.6% → worst observed bad run (−1.5%) lands
  ≈ 82.7% instead of 81.7%. Remaining E2E-only lines (SsdpService
  ServiceGroup registration, MultiInterfaceSsdpService) intentionally left to
  the gated L3 E2E — unit-driving them needs the same seams the flake fixes
  added and is out of scope for the floor target.
- 2026-12-19 — **stomp ✅**: 82.0% (good-run 85.11%) → **86.63%** (1309/1511,
  +~30 codec lines) with 6 new methods across the TWO codec test classes
  (the uncovered lines were pure codec/stream logic, not E2E timing):
  core/StompCodecTest +4 (decode range-validation arms, every findFrameEnd
  error arm incl. CRLF/escaped-colon/content-length/strict-NULL, strict vs
  non-strict body arms + bare-EOL HEARTBEAT, unescapeHeaderValue all escapes
  + unknown-escape pass-through), codec/StompCodecTest +2 (legacy codec CRLF
  header fallback arm, command-only branch). Gotchas (all test-side): the
  legacy CRLF fallback keeps the second CRLF as a body prefix (pinned,
  production as-is); the STOMP 1.2 colon escape is `\c` (`\:b` is unknown →
  unchanged); Java `\x00` is an illegal escape (use `\u0000`). 264/0 (badge
  258 → 264). Also flagged (untested by design): the legacy codec's
  getBufferFromPool/returnBufferToPool are DEAD CODE (encode inlines the pool
  logic) — deletion candidates for a future cleanup.
- 2026-12-19 — **floors verified, no floor changes (task #15)**: the
  zero-headroom condition (finding 4: seven modules within 0.4 % of their
  floor) was resolved BY the lifts, not by moving floors — post-lift local
  measurement vs floor: service 83.15 vs 81 (+2.15), graphql 85.51 vs 82
  (+3.51), ssh 83.29 vs 81 (+2.29), upnp 84.22 vs 81 (+3.22), spnego 84.13
  vs 80 (+4.13), terminals-base 95.03 vs 80 (+15.0), amqp 82.9 vs 82 (+0.9,
  stable — not in the 14), and the eight default-0.80 lifted modules
  (stomp/coap/http2/mysql/wamp/http3/mqtt/xmpp) at 83.37–89.32. Ratcheting
  floors UP to the new measurements before the first CI run on the lifted
  code would recreate the D-41 miscalibration the gate failure exposed
  (CI measured 1–3.1 % below local on stomp/upnp pre-lift); the D-52
  precedent is to calibrate floors to the CI measurement with a variance
  margin. FOLLOW-UP (post-CI): after the next Coverage Gate run on this
  branch, ratchet any floor whose new CI measurement allows (floor5 of
  CI-measured minus margin), per the existing ratchet policy. Watch list
  (not in the 14, coverage NOT lifted): rtsp 85.1 vs 85, acl 89.1 vs 89,
  ldap 85.2 vs 85, imap 92.4 vs 92 — thin headroom but zero observed CI
  variance; lowering would violate the ratchet, lifting is out of scope
  of the owner directive (14 modules ≤ 82.2 %).
- 2026-12-19 — **final local verification (task #17)**: full fresh local
  gate run (`rm` all execs/test-results/reports, then
  `./gradlew test -PenableCoverage=true jacocoTestReport jacocoCoverageGate`,
  5 m 41 s): all 14 lifted modules ABOVE their floors with margin
  (coap 87.3, service 83.2, spnego 84.1, ssh 83.3, http2 88.4, mysql 85.3,
  upnp 84.2, wamp 85.2, http3 89.3, stomp 86.6, graphql 85.5, mqtt 83.4,
  xmpp 85.1, terminals-base 95.0), AGGREGATE 87.2 % ok, every module's
  test task green (0 failures). The ONLY gate failure is
  `:lego-flow-cluster-discovery 73.9 % < floor 95 %` — a DOCUMENTED,
  PRE-EXISTING, platform-specific deviation, NOT a regression: its
  unicast wire-path suite (`MdnsUnicastWireCoverageTest` + the mDNS
  integration/browser/querier tests — 20 of the 130 tests) is
  `@EnabledOnOs(OS.LINUX)` because the macOS dev machine's Chrome +
  mDNSResponder hold sockets on *:5353 and steal the unicast datagrams
  (BSD REUSEADDR) — module CLAUDE.md documents the gate and that the 95 %
  floor is the Linux/CI measurement. On CI (ubuntu) those tests run and
  the module is at its D-41 95.8 %. No change made (module untouched by
  this effort; evidence gate — no defect demonstrated, the skip is by
  design). Local-gate caveat: on macOS dev machines the gate will show
  cluster-discovery BELOW until the suite can run; the authoritative
  measurement is the CI gate.
- 2026-12-19 — **CI 136301938294 fixes: upnp pending-claim bound + http3 clock-seam determinism (task #18/#19)**: the first CI run of the lifted branch failed exactly 2 tests — (a) ubuntu part c `:lego-flow-upnp` `MediaServerDeviceSsdpE2ETest`: the 90 s discovery latch starved with BOTH legs alive (4 NOTIFY, 36 M-SEARCH, 1 fetch attempt, no FailedDevice) — the in-flight sibling of the 135085157416 bug: the 2026-12-18/19 work bounded the FAILED state (`FAILED_RETRY_AFTER`) but never the IN-FLIGHT state (`pendingFetches` Set, cleared only in the fetch's finally — one fetch stalled in `httpClient.send` parked the UDN behind the dead claim); fix = timestamped claims + `PENDING_STALE_AFTER` 30 s (D-38 scale) + `claimFetch` stale-reclaim + per-claim conditional removal, 2 pins in `ControlPointFailedRetryTest` (fresh-suppress / stale-reclaim, holding-`HttpServer` rig, SearchResponse sync-claim seam), mutation-verified; coverage 84.22 → 84.26 % (floor 0.81), badge 549 → 551. (b) macos `:lego-flow-http3` `QuicLossDetectionTest.testTimeThresholdLossDetection`: MY OWN new test from the lift — a ratio of wall-clock sleeps (60 ms aging vs 9/8 × max(smoothed, latest) from sleep(15) samples); the documented macOS/Windows sleep overshoot (50 ms+) inflated the RTT samples past the aging → the branch flipped on macOS only; the lift's "lower-bound stimuli" claim was the wrong sizing argument — a sleep is only a LOWER bound; fix = package-private `LongSupplier` clock seam in `QuicLossDetection` (no public API change) + both tests rewritten in place with explicit timestamps, zero sleeps, exact assertions (still 15 tests); coverage 89.32 → 89.34 % (floor 0.80). Guidelines added (the missing pieces the user asked about): root AGENTS.md Testing rule (explicit clock seam for timing branches; time-bound in-flight guard states) + `doc/AGENTS_test_patterns.md` §16 (timing-threshold tests: explicit clock, never sleep stimuli; when a guaranteed-elapse sleep is still legitimate) + upnp AGENTS.md (the claim bound + the SearchResponse-vs-DeviceDiscovered claim-thread nuance). Modules' doc/REQUIREMENTS.md + the top doc/REQUIREMENTS.md carry the per-module entries.
- 2026-12-19 — **CI 136373492986 fixes: service SpscHandoff budget scale + dns one-shot per-connection state (task #21/#22)**: the FIRST COVERAGE-ENABLED CI run of the branch (JaCoCo on every worker atop the D-53 1 g cap) failed exactly 2 jobs, both ubuntu part c, both the same class of gap — per-connection / per-wait sizing that presumes a load-free regime the part-c worker does not run. (a) `:lego-flow-service` `PipelineByteTransportSpscHandoffTest.lockstepHandoff100kIterationsKeepsOrderAndNoLostWake`: exactly one 1024-byte chunk short (102400000 vs 102398976) — the class's 5 s consumer budget expired while the producer vthread was mid-stall under the documented 5–15 s dispatch regime (+JaCoCo this run); the "load-free micro-suite" presumption in the budgets was the defect, the handoff code was never at fault. Fix = budgets ride the D-38/D-39 scale (30 s waits, 90 s on BOTH lockstep sides — a whole-machine stall burns both budgets at once, 180 s join backstop) + the wake/interrupt latency pins assert against the budget with regime headroom (`< 25 s`; a lost wake burns the full 30 s and reads indistinguishably from a real timeout) — test-only, no production change; plus the new `PipelineByteTransport(DataChannel, int initialRingCapacity)` constructor (validated 1..MAX_INBOUND) with 2 pins in the existing `PipelineByteTransportRingBufferTest` (small-start growth, validation arms), mutation-verified. (b) `:lego-flow-dns:test` worker OOM at the 1 g cap (277 MB hprof ≈ 91 KB/connection): NO structural leak — local probe (3200 one-shot exchanges, weak refs, live-heap sampling, manager-map reflection, under JaCoCo+1 g) = flat ~5.8 MB live, zero retained transports, zero open accepted channels; load-dependent: ~3000 accepted connections × ~160 KB state (TWO 64 KB rings + 8 KB buffers) with in-flight state outliving its window under the stall regime, and the accepted sockets never closed deterministically (the manager's EOF path cancels the key but never closes the accepted channel — release waited on the GC cleaner for the whole run). Fix = protocol-sized 4 KB initial rings BOTH one-shot sides (handler `TCP_RING_INITIAL`, client `TCP_FALLBACK_RING_INITIAL`; growth semantics unchanged, ~5× smaller per-connection state) + deterministic `closeAcceptedChannel` in the handler's `onDisconnect`/`onError` (idempotent, failure contained) + 1 two-arm pin in the existing `DnsServerServiceEndToEndTest` (healthy close asserted on the real socket's `isOpen()`; the failing arm via JDK 25 `implCloseSelectableChannel` injection — `close()` is final in the SPI base), mutation-verified. No floor changes. service 487 → 489 (coverage 83.18 %, floor 0.81), dns 520 → 521 (coverage 83.46 %, floor 0.83, +0.46 % headroom; `DnsServerServiceHandler` class 52.6 → 71.9 %). Guidelines: root AGENTS.md Testing rule (wait budgets ride the load regime the worker runs in, not the suite label; latency pins against the budget with regime headroom) + `doc/AGENTS_test_patterns.md` §17. Both suites green under the CI regime (CI env + 1 g + JaCoCo) and under concurrent 4-suite load. FOLLOW-UP (post-CI): watch the next Coverage Gate run — service measured 83.18 local vs the 83.15 the previous lift recorded (the 2 ring pins cover the new constructor); dns at 83.46 local has +0.46 % headroom over its 0.83 floor (the one thin-headroom module of the 14 — if the gate flips on byte-identical code, diff the per-module % per D-55 and add pin tests, never lower the floor).
- 2026-12-19 — **CI 136453263455 (2nd coverage run of the branch): the dns worker OOM'd AGAIN with the previous entry's fixes in the code (run = "Merge ee5a4ea8 into 03c967fa") → machine-level root cause, fixed at 3 levels**: the log shows a sustained ~6 min machine-wide memory crisis on the 4-core/15 GB part-c agent (upnp E2E starved 13:40:20; a worker OOM'd + dumped 13:40:23; JPLISAgent !errorOutstanding NATIVE exhaustion 13:43:29; dns worker Java-heap death 13:46:09 — the dns worker was the LAST victim, 302 MB hprof artifact 17312153853). Classification: environmental coupling at the MACHINE level — the coverage regime (JaCoCo on every worker) exceeds the D-53 budget computed WITHOUT JaCoCo (a trivial dns test worker peaks ~760 MB RSS at the 1 g cap + JaCoCo; 4 in sustained peak on 15 GB cross the ceiling). BOTH OOM runs of the branch (136373492986, 136453263455) were COVERAGE runs; non-coverage runs on the machine class ran green. Fixes: (a) ci.yml ubuntu part job runs ONE WORKER DOWN when -PenableCoverage=true (macos/windows run without the JaCoCo flag — untouched; ssh single-suite — untouched); (b) dns: the one-shot server closes the accepted socket at exchange COMPLETION (onConnect finally after the flush — kernel orders FIN after the data) instead of waiting for the client's FIN + EOF dispatch (the stall-window backlog of in-closing connections); (c) dns structural audit (3rd dns CI failure → full isolation review): the ONE heavy-churn workload in the suite is the one-shot race loop (3000 real-socket exchanges; everything else ≤ 60 or in-memory; the 1100×5 eval is CI-excluded) — its count sized machine load, not the pin (D-16 fails pre-fix at ~1 %/exchange, failures within the first ~100) → 3000 → 500 (≈ 99.4 % pre-fix failure probability at 1/6 churn). Guideline: doc/AGENTS_test_patterns.md §17 "The same discipline for stress counts". Verification: dns clean local 521/0, CI regime 519/0, concurrent 5-suite load (dns+service+ftp+upnp+postgresql, 4 workers, 1 g + JaCoCo) all green; E2E truncation (full 60-record answer with the earlier close) green in all three. No floor changes; test counts unchanged (dns 521, service 489). FOLLOW-UP: next coverage run is the test of the worker reduction — the job log must show "Coverage run: workers reduced to …"; a residual OOM would mean the NON-coverage sizing itself is short (a D-53 miscalibration, escalate to the heap cap). The upnp E2E of this run starved inside the same machine crisis (separate module — iot/upnp).

## 2026-12-19: CI 136515663532 (macos) — pg session-teardown latch starved at 90.09 s → six-module deterministic-drive fix (not a coverage-floor task; recorded for plan continuity)

- The macos-only failure of the run: `PgServiceBranchE2ETest.testSessionDisconnectRemovesClientState` consumed the D-39 90 s latch (the chain — client close → manager EOF dispatch → handler onDisconnect → listener — is 3–4 manager-thread hops; the window showed the machine at ~30 s per dispatch via the imap pacing). Structural fix, not a budget: all SIX service-branch E2E teardown tests (pg, mysql, redis, imap, smtp, telnet-gateway) now drive the removal through the handler's public `onDisconnect` on the rig's accepted channel (listener synchronous; first-caller-wins idempotency no-ops the background FIN; the latch degrades to a race fallback). No test-count change (6 rewrites), no production-code change.
- Verification: 6 E2E classes clean + 8-suite concurrent load (4 workers, `--no-build-cache`) green 5m 07s; telnet mutation arm red in 34 s. Family entries in the six module doc/REQUIREMENTS.md; guideline in doc/AGENTS_test_patterns.md §18; D-38 bullet corrected in root AGENTS.md.
- Coverage impact: NONE (no new lines in production code; the changed lines are test-only). NEXT COVERAGE RUN: the worker-reduction canary ("Coverage run: workers reduced to …") still to be observed on ubuntu part c — unchanged from the 136453263455 follow-up.
