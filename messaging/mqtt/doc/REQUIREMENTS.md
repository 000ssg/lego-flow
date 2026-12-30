# MQTT Module — Requirements

## Timeline Overview

- **Module Added**: May 2026
- **Tests**: 146
- **Dependencies**: blocks (DP/DF), service (TCP transport)
- **Standards**: MQTT v3.1.1 (OASIS), MQTT v5.0

---

## Requirements

### Packet Codec
1. Encode and decode all 15 MQTT control packet types in binary format
2. Parse fixed header: packet type (4 bits), flags (4 bits), remaining length (variable-length encoding)
3. Parse variable headers specific to each packet type (e.g., CONNECT flags, packet identifiers)
4. Handle payload encoding for CONNECT (client ID, will topic/message, username, password), PUBLISH (application message), SUBSCRIBE (topic filters + QoS), UNSUBSCRIBE (topic filters)
5. Support MQTT v5.0 properties section in variable headers
6. Validate packet structure and reject malformed packets

### Topic Engine
1. Maintain a topic tree data structure for efficient message routing
2. Match subscriptions against publish topics with wildcard support
3. Single-level wildcard (+): matches exactly one topic level
4. Multi-level wildcard (#): matches zero or more levels, must be last character
5. Store retained messages per topic (one per topic, replaced on new retained publish)
6. Deliver retained messages to new subscribers matching the topic filter
7. Handle system topics ($SYS/) that are not matched by # at the beginning

### QoS Delivery Flows
1. QoS 0 (at most once): single PUBLISH, no acknowledgement, no retry
2. QoS 1 (at least once): PUBLISH -> PUBACK, retry PUBLISH if PUBACK not received
3. QoS 2 (exactly once): PUBLISH -> PUBREC -> PUBREL -> PUBCOMP, four-step handshake
4. Track inflight messages with packet identifiers (16-bit)
5. Retry unacknowledged messages with configurable timeout
6. Downgrade QoS when subscription QoS < publish QoS

### Session Management
1. Clean session (v3.1.1) / clean start (v5.0): discard all state on connect
2. Persistent session: preserve subscriptions and queued QoS 1/2 messages across disconnects
3. Queue QoS 1/2 messages for offline persistent-session clients
4. Deliver queued messages on client reconnection
5. Session expiry interval (v5.0): remove persistent session after configurable timeout
6. Generate unique client identifiers when client provides empty client ID

### Broker
1. Accept TCP connections and perform CONNECT/CONNACK handshake
2. Maintain client registry with connection state tracking
3. Route published messages to subscribers via topic tree
4. Enforce maximum QoS per subscription
5. Handle client keep-alive with PINGREQ/PINGRESP
6. Detect client timeout and trigger will message delivery
7. Support configurable maximum connections, message size, and inflight limits
8. Thread-safe concurrent access using virtual threads

### Client
1. Establish TCP connection and send CONNECT with configurable options
2. Subscribe to topic filters with per-subscription QoS
3. Publish messages with QoS 0/1/2 and optional retain flag
4. Auto-reconnect with configurable delay and backoff
5. Keep-alive via periodic PINGREQ with configurable interval
6. Track inflight QoS 1/2 messages and handle acknowledgements
7. Support Last Will and Testament configuration

### Last Will and Testament
1. Configure will topic, payload, QoS, and retain flag at connect time
2. Broker stores will message associated with client session
3. Deliver will message when client disconnects ungracefully (connection lost, keep-alive timeout)
4. Do not deliver will message on graceful DISCONNECT
5. Support will delay interval (v5.0)

### Demo Applications
1. SimpleBrokerDemo: start broker, accept clients, route messages
2. PubSubDemo: client publish/subscribe with QoS levels and wildcards
3. RetainedMessageDemo: retained messages and last will behavior
4. SessionPersistenceDemo: clean vs persistent sessions with offline queuing
5. MultiClientDemo: multiple clients with mixed QoS and topic patterns

---

## Commit: `TBD` - Stream-Oriented ByteBuffer Codec (2026-07-06)

### Original Request
> "check all protocol implementations for correct handling of data split over multiple data buffers"

### Reformulated Requirements
1. MqttCodec must correctly handle MQTT packets split across multiple TCP reads (ByteBuffer stream semantics)
2. Codec must accumulate partial data internally and emit complete packets only when fully received
3. Per-connection codec instance ensures no cross-connection state leakage

### Final Design Decisions
- Added internal `ByteBuffer accumulator` field to MqttCodec for buffering partial packets
- Added `combineWithAccumulator()` to merge accumulator contents with new incoming ByteBuffer data
- Added `hasBufferedData()` to check whether the accumulator holds incomplete packet data
- Rewrote `decodeAll()` to combine the accumulator with new input, decode complete packets in a loop, catch `BufferUnderflowException` for partial packets, and save the remainder back to the accumulator
- MqttBroker creates one MqttCodec per connection; accumulation is handled internally by MqttCodec (confirmed with comment in MqttBroker)

### Implementation Details
- Modified `MqttCodec.java`: added accumulator field, `combineWithAccumulator()`, `hasBufferedData()`, rewrote `decodeAll()` loop
- Modified `MqttBroker.java`: added comment confirming per-connection codec instance

### Test Coverage
- No new tests added (total: 193)

### Cost Estimate
| Metric | Value |
|--------|-------|
| Background agents | 1 (MQTT codec fix) |
| Agent tokens | ~41K |
| Agent tool calls | ~10 |
| Agent wall time | ~1 min |
| Files created/modified | 2 |
| Lines added/removed | +69 / -7 |
| Tests added | 0 (total: 193) |

---

## 2026-12-08: CI run 130048558049 fix (WIP.md D-33) — idempotent service-branch teardown

### Context
`MqttClientService` carried the same latent race the ssh E2E exposed on
macos-latest: `MqttClientChannelHandler.onDisconnect` (selector thread)
auto-disconnects the service, and an explicit `disconnect()` closes the
very channel whose death triggers the handler, so both threads pass the
`isConnected()` TOCTOU guard and race to `transitionTo(STOPPED)`; the
loser throws `StateTransitionException` (STOPPED → STOPPED).

### Change
- **`MqttClientService`** — idempotent teardown: a one-shot
  `AtomicBoolean` claim at the top of `doDisconnect`; the racing
  disconnect is a no-op, not an exception (STOPPED is terminal, so the
  claim cannot strand a second lifecycle; every other invalid transition
  still throws). Same fix as `SshClientService` (D-33).

### Verification
- `./gradlew :lego-flow-mqtt:test` — 363 tests, 0 failures

See WIP.md D-33.

---

## 2026-12-15: opt_2 P0-3 — SPSC handoff wake in the one-shot receive

### Context
The service module's `PipelineByteTransport` replaced its inbound AQS
`Semaphore` with a volatile flag + `LockSupport` park SPSC signaling
(opt_2 P0-3). `MqttPipelineTransport` drove the old Semaphore directly in
its one-shot `receiveWithTimeout` — the only pipeline-transport subclass
outside the service module that did.

### Change
- **`MqttPipelineTransport`** — the one-shot wait now drives the
  parent's `waitForData(unit.toMillis(timeout))` (the production wait
  section) instead of `available.tryAcquire`; the wake → fetch shape,
  the 0-fetch-on-EOF outcome, and the interrupt-preserving exit are
  all preserved (the parent's wait checks the ring, the EOF latch, the
  open flag, and the interrupt flag per park slice).

### Verification
- `./gradlew :lego-flow-mqtt:test` — 363 tests, 0 failures (post-change).

See doc/plans/opt_2/WIP.md (Phase 2, O2-9).

---

## 2026-12-15: D-16 accept-path race — idempotent per-channel transport creation (opt_2 WIP O2-11)

### Background
The manager's accept path is not ordered with the first read (enforce_dpdf WIP D-16): the accepted channel is registered and the selector woken **before** `fireConnect` runs, so a fast client's first bytes can be dispatched as `onRead` before `onConnect` creates the per-channel transport. The dns one-shot TC→TCP path hit exactly this in the opt_2 Phase 3 full-suite regression (opt_2 WIP O2-11) and dropped the bytes on the null map lookup; `MqttBrokerChannelHandler` carried the same `get()` + drop shape.

### Changes
- **`MqttBrokerChannelHandler`** — the per-channel transport pair (inner `MqttPipelineTransport`, outer `MqttTlsTransport` when TLS is configured) is created through an extracted `newTransport` factory run as `transportByChannel.computeIfAbsent(channel, this::newTransport)` from **both** `onConnect` and `onRead`: whichever event wins the race, the pair exists exactly once and the early read is buffered, not dropped. The factory wraps TLS initialization in `IllegalStateException` because a `computeIfAbsent` mapping function cannot throw checked exceptions (`createSslContext` throws `GeneralSecurityException`/`IOException`); `onRead` handles an initialization failure exactly as `onConnect` did pre-D-16 (log + close).

### Verification
- `./gradlew :lego-flow-mqtt:test --rerun` — 363 tests, 0 failures. D-16 battery: dns 520 / ssh 940 / amqp 446 / stomp 258 / kafka 1321 / mqtt 363 — 0 failures.

See doc/plans/opt_2/WIP.md (O2-11) and service `doc/ARCHITECTURE.md` § "Accept Path Contract (D-16)".

---

## 2026-12-16: MqttBrokerTest retain race — QoS 0 write-vs-apply window made deterministic (CI run 134509043768)

### Background
CI run 134509043768 (part a) failed 1/363: `MqttBrokerTest.testRetainedMessageCleared:255` — "expected: 1L but was: 0L" in ~300 ms: the new subscriber received the stale retained message. Root cause is a TEST-SIDE race, not a broker bug: the test's publishes are QoS 0 (no ack) — the client's publish future completes on the client-side write, while the broker applies the retain (de)registration on its own session thread (the in-memory transport still crosses the thread via its delivery queue). `MqttBroker.handleSubscribe`'s retained delivery is synchronous before SUBACK, so the fixed 50/200 ms sleeps AFTER the subscribe cannot cover the window; under the part-a load regime (4 workers + the JaCoCo-instrumented run) the subscribe was processed before the removal, and the subscriber correctly (per spec) received the stale retained message. `testRetainMessage` carried the same window in reverse (subscribe processed before the put → the subscriber receives nothing → `received` empty).

### Changes
- **`MqttBrokerTest`** — new bounded waits `awaitRetainPresent(topic)` / `awaitRetainRemoved(topic)` poll `broker.getRetainStore().get(topic)` (5 s deadline, 5 ms tick) before the test subscribes, so each retain test asserts the broker-side state it tests rather than cross-thread timing. Broker behavior unchanged — it is spec-compliant (a QoS 0 publisher gets no ordering guarantee; a subscriber arriving before the removal receives the retained message).

### Verification
- `./gradlew :lego-flow-mqtt:test` — 363 tests, 0 failures.
- `MqttBrokerTest` stress — 15 consecutive `--rerun` iterations, 15/15 green (result XML: 15 tests, 0 failures, 0 skipped).

---

## Document Maintenance

- This document is append-only for commit sections
- Requirements updated with each feature addition

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — code-vs-doc verification sweep

- `AGENTS.md` / `README.md` / `doc/ARCHITECTURE.md` — the auto-reconnect claims removed (the client never reconnects: connection loss fires `MqttCallback.onConnectionLost`; reconnect is caller-driven — the javadoc overclaim was left in the code, noted in the sweep report); the retained message store (`RetainStore`) is broker-side, the `topic` package line now names the shared-subscription registry; keep-alive is one PINGREQ per interval; the broker quick start uses the real `MqttBroker(MqttBrokerConfig.defaults())` ctor.

## 2026-12-18: code — javadoc overclaims corrected (no behavior change)

- `package-info.java` — "client with automatic reconnect" reworded: connection loss fires `MqttCallback.onConnectionLost`, reconnection is caller-driven. The package declaration also corrected from `ssg.legoflow.mqtt` to `ssg.legoflow.messaging.mqtt` to match the source directory (javac was lenient; the declaration was wrong).
- `MqttCallback.java` — the `onReconnected` javadoc no longer claims the client invokes it ("Called when the client has successfully reconnected" — it never does); the method is documented as reserved for callers managing reconnection externally.
- Verification: `:lego-flow-mqtt:compileJava` + `compileTestJava` clean (javadoc-only change, no behavior change).

## 2026-12-19: Deterministic branch-coverage lift — 82.15% → 83.37%

Part of the coverage-variance effort (CI 135790202944 gate failure on run-to-run
measurement variance): lift every module ≤ 82.2% above 82% with ≥ 0.5% headroom,
by DETERMINISTIC tests only — three new methods in the existing `MqttCodecTest`
(the module's uncovered lines were pure codec/stream logic, not E2E timing).

- `testUnsubAckRoundTrip` — the UNSUBACK encode/decode arms were untested:
  MQTT 5.0 (one reason code per topic, V5_0 property branch) and MQTT 3.1.1
  (packet id only).
- `testAuthRoundTrip` — the AUTH encode/decode arms (MQTT 5.0-only packet).
- `testDecodeAll_multiplePacketsAndPartialAccumulation` — the entire
  stream-oriented path was untested: two complete packets in one read, the
  < 2-byte remainder break arm, the `BufferUnderflowException` partial-packet
  catch arm (≥ 2 bytes but incomplete), and the accumulator
  save/recombine/`hasBufferedData` lifecycle.
  Gotchas (all test-side): the `decodeAll` input buffers must be in FLIPPED
  state (the codec reads `remaining()`, so a post-`put` buffer hands over zero
  bytes); and sequential streaming halves must be copied by ABSOLUTE index
  (`fresh.get(i)`) — reads through `duplicate()` do not advance the original,
  which silently re-serialized byte 0 into the second half.

**Result**: 366 tests (was 363), 0 failures; line coverage 82.15% → 83.37%
(1840/2207) on a single local run — deterministic, no variance surface.

README Tests badge: 363 → 366.

## 2026-12-22: interops-ext — MqttClientService.disconnect now unregisters its primary channel (the leak the §8.3 guard exposed)

### Background
CI 138133924006, `interop-messaging-core` job: `MqttMosquittoInteropTest` 2/3 failed with `IllegalStateException: Service name 'interop-mqtt-...' already has a registered primary channel`. The PER_CLASS rig shares ONE `SelectableChannelManager` across tests and reuses one descriptor name; `doDisconnect` closed the client but never called `unregisterChannel` — the manager's 1:1 `channelsByService`/`pipelinesByService` entries stayed in place, so the second test's connect of the same name hit the collision guard added for the kafka-txn-hang (the pre-guard shape was a silent cross-wire of the two services' event pipelines). Every other service-layer client (Stomp/XMPP/Kafka/...) already unregisters on disconnect — the MQTT client was the one missing it.

### Changes
- `MqttClientService.doDisconnect` — after the client close, `ctx.getChannelManager().unregisterChannel(this)` (guarded; synchronous on the caller thread, so the name is free for reuse the moment disconnect returns; the `teardownClaimed` CAS already makes this run exactly once across the explicit/handler teardown race). `MqttBrokerService` already unregisters its server channel — no change there.

### Verification
- `:lego-flow-mqtt:test` green; `:interop-tests` `interop-messaging-core` group 15/15 (MQTT 3/3, Stomp 3/3, AMQP 6/6) — three consecutive runs, result XML verified.

## 2026-12-30: Task #28 (follow-up) — README demo names converted to source-file links

the mqtt README's demo list now links each demo to its source file in the demos module (the category-parent README tables from the documentation-arc commit carry the same link format; the count/rot surface is zero — no test counts, no demo-count prose).

## 2026-12-30: doc/specs pin — reference specs pinned locally (task #48)

doc/specs: OASIS MQTT 3.1.1 + MQTT 5.0 (mqtt-v3.1.1-os.pdf, mqtt-v5.0-os.pdf) local copies. doc/specs/README.md documents the content with source URLs. README.md Documentation section + doc/COMPLIANCE.md now reference doc/specs (project-wide doc/specs rule, root AGENTS.md).
