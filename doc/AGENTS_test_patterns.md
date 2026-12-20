# Test Patterns & Anti-Patterns

Reusable test patterns for CI reliability. Load when writing or fixing tests.

> **Root AGENTS.md**: See [../AGENTS.md](../AGENTS.md) for project-wide conventions.

---

## 1. Synchronization: Latch + Timeout (not Thread.sleep)

### Anti-Pattern ❌: Thread.sleep as primary sync
Never use `Thread.sleep(N)` to wait for async operations on CI. Virtual-thread executors can be delayed 5-15 seconds under parallel test load.

### Correct Pattern ✅: CountDownLatch with generous timeout
```java
var readyLatch = new CountDownLatch(1);
// ... setup callback that calls readyLatch.countDown() ...

// Perform operation with generous timeout
result = client.operation(..., Duration.ofSeconds(5));

// Verify callback was invoked as post-condition check
assertThat(readyLatch.await(2, TimeUnit.SECONDS)).isTrue();
```

## 2. Polling with Deadline

### Anti-Pattern ❌: Fixed short timeout
Never use fixed timeouts < 5 seconds for network I/O on CI.

### Correct Pattern ✅: Poll with deadline
```java
long deadline = System.currentTimeMillis() + 10_000;
while (!conditionMet()) {
    if (System.currentTimeMillis() > deadline) break;
    Thread.sleep(50); // 50ms polling interval
}
assertThat(conditionMet()).isTrue();
```

## 3. Callback Ordering: Latch Before Assertions

### Anti-Pattern ❌: Assert before latch verification
If the assertion throws, you lose visibility into whether the callback executed.

### Correct Pattern ✅: Store results, assert after latch
```java
final String[] responsePayload = {null};
var responseReady = new CountDownLatch(1);

// Setup callback that sets responsePayload[0] and counts down latch
result = client.operation(...);
assertThat(result).isNotNull();
assertThat(responseReady.await(2, TimeUnit.SECONDS)).isTrue();
assertThat(responsePayload[0]).isEqualTo(expected);
```

## 4. Connection Count Assertions

### Anti-Pattern ❌: Immediate assertion
Virtual-thread executors process connections asynchronously.

### Correct Pattern ✅: Poll with generous timeout
```java
int countBefore = server.connectionCount();
client.connect(..., Duration.ofSeconds(10));

long deadline = System.currentTimeMillis() + 15_000;
while (server.connectionCount() <= countBefore) {
    if (System.currentTimeMillis() > deadline) break;
    Thread.sleep(50);
}
assertThat(server.connectionCount()).isGreaterThan(countBefore);
```

## 5. Unstable Baseline in @Ordered Tests

### Anti-Pattern ❌: Delta against previous count
Previous tests' virtual-thread cleanup may not have completed.

### Correct Pattern ✅: Absolute minimum
```java
client.connect(...);
assertThat(server.connectionCount()).isGreaterThanOrEqualTo(1);
// Never assert: server.connectionCount() == countBefore after disconnect
```

## 6. Callback APIs Must Be Testable

### Anti-Pattern ❌: Callback without entity identity
```java
// Test cannot tell which node changed — must sleep
checker = new HealthChecker(interval, threshold, probe, i -> latch.countDown());
```

### Correct Pattern ✅: BiConsumer with entity ID
```java
checker = new HealthChecker(interval, threshold, probe, (nodeId, failures) -> {
    if ("n1".equals(nodeId) && failures >= threshold) latch.countDown();
});
```

## 7. Self-Referencing Constructor Lambdas

### Anti-Pattern ❌: Lambda references the variable being initialized
```java
// COMPILE ERROR: variable might not have been initialized
Checker checker = new Checker(params, (nodeId, failures) -> {
    checker.status(nodeId); // ← references checker
});
```

### Correct Pattern ✅: Use lambda parameters only
```java
Checker checker = new Checker(params, (nodeId, failures) -> {
    if (failures >= threshold && "n1".equals(nodeId)) latch.countDown();
});
```

## 8. In-Memory Transport Signaling

### Problem
In-memory transports connect two threads. Without proper signaling, the reader blocks with timeouts that race against CI scheduling.

### Anti-Pattern ❌: Busy-spin with onSpinWait
```java
ByteBuffer data = inbound.poll();
if (data == null) { Thread.onSpinWait(); continue; }
```

### Anti-Pattern ❌: Second-level timeouts
```java
ByteBuffer data = inbound.poll(5, TimeUnit.SECONDS);
```

### Correct Pattern ✅: Queue signaling with platform thread for server
`LinkedBlockingQueue.poll(timeout)` uses `signal()` — when the sender calls `offer()`, it wakes the waiting thread immediately via `LockSupport.unpark()`.

**Critical: Run the server side on a platform thread.** Two virtual threads both blocking on `poll()` compete for carrier threads on CI runners with 40+ modules testing simultaneously. A platform thread can block indefinitely and wake instantly.

```java
// Server runs on platform thread (not virtual thread)
Thread.ofPlatform().start(() -> serverContainer.handleConnection(serverSide));

// Transport receive() uses poll(Long.MAX_VALUE) — wakes on offer()
@Override
public int receive(ByteBuffer buffer) {
    return receiveWithTimeout(buffer, Long.MAX_VALUE, TimeUnit.MILLISECONDS);
}
```

**Reference**: `InMemoryTransport` in `messaging/amqp/`

## 9. In-Process Two-Thread Tests

### Anti-Pattern ❌: Two virtual threads coordinating over queues
When both client and server use virtual threads, carrier thread starvation causes silent deadlock on CI. No latch or timeout can fix this — it's a resource contention issue.

### Correct Pattern ✅: Server on platform thread + latch synchronization
```java
// Server runs on platform thread — avoids carrier contention
Thread.ofPlatform().start(() -> serverContainer.handleConnection(transportPair.server()));

// Wait for server to start (latch fires before server blocks on poll())
assertThat(serverStarted.await(3, TimeUnit.SECONDS)).isTrue();

// Client connects on the test's virtual thread
try (var client = new AmqpClient(config)) {
    client.connect("test", Duration.ofSeconds(10));
}
```

### When to delete instead of fix
If an in-process test fails on CI for 3+ cycles across platforms despite fixes, **delete it**. The `AmqpServiceIntegrationTest` (TCP-based) already covers the same flow. See `InProcessIntegrationTest` deletion (AMQP) for precedent.

## 10. Async Counter Race Conditions

### Anti-Pattern ❌: Insufficient retries
```java
int retries = 10;
while (counter <= before && retries-- > 0) { Thread.sleep(50); }
```

### Correct Pattern ✅: 40×100ms retry minimum
```java
int retries = 40;
while (counter <= before && retries-- > 0) { Thread.sleep(100); }
```

## 11. Windows TCP Connect Timeout

On Windows, connecting to a closed port hangs for 30+ seconds (no RST).

### Correct Pattern ✅: Explicit connect timeout
```java
var socket = new Socket();
socket.connect(new InetSocketAddress(host, port), 5_000);
```

## 12. NATS Virtual Thread Delivery Race

`publish()` completes when the PUB command is written — not when subscribers process it.

### Correct Pattern ✅: Request/reply or synchronization barrier
```java
// Best: request/reply blocks until reply arrives
NatsMessage reply = client.request(subject, data, Duration.ofSeconds(5));

// Acceptable: small sync delay before assertion
publisher.publish(subject, data);
Thread.sleep(100);
latch.await(5, TimeUnit.SECONDS);
```

## 13. PipelineByteTransport: Enqueue-Only Send Rule

**Critical**: `PipelineByteTransport.send()` must NEVER write directly to the underlying `DataChannel`. The channel is owned by the `SelectableChannelManager`'s selector thread. Concurrent writes from the calling thread race with the selector's read/write, causing silent message loss.

### Anti-Pattern ❌: Immediate channel write
```java
// UNSAFE — races with selector thread
public void send(ByteBuffer data) {
    channel.write(data); // DON'T DO THIS
}
```

### Correct Pattern ✅: Enqueue a COPY + selector-driven write
The queued element must be a COPY, not a `duplicate()` view. The drain happens LATER, on the selector's write event, in another thread — a queued view holds whatever the array contains AT DRAIN TIME, not at send time. Stream-based protocol cores write through a working buffer that is re-filled on every flush, so a batch of enqueued views all alias one array and the drain writes near-identical copies of the last flush (enforce_dpdf Phase 10, PostgreSQL: a startup batch drained as duplicates — the copy is exactly the fix).

```java
public void send(ByteBuffer data) {
    int n = data.remaining();
    // Pool-sourced copy (≤ 64 KiB = BufferPool.MAX_POOLABLE_CAPACITY;
    // larger copies allocate directly) — returned in onWrite after its
    // LAST byte is written (a partial write keeps it checked out via the
    // head-requeue), and in close() for whatever the queue still holds.
    var copy = BufferPool.getBuffer(n);
    copy.put(data);   // reads from data's position → caller's position
                      // advances to the limit (the consume contract)
    copy.flip();
    // Enqueue for the selector thread; drain happens in onWrite, under
    // the write lock, with the D-4 head requeue for partial writes.
    outbound.offer(copy);
    registerWriteInterest();
}
```

### Test Implications
- Unit tests must call `onWrite()` to trigger actual channel writes (manual pump rigs over a queue-backed fake channel need no production selector)
- Integration tests must wait for outbound queue drain before assuming data is on the wire (one-shot connections that close right after their final message need `flush(timeout)` before `close()` — `close()` discards unflushed bytes)
- Never assert `channel.written()` immediately after `send()` — it will be empty

### Reference
- `PipelineByteTransport.send()` — canonical implementation (copy-at-enqueue, BufferPool, D-4 head requeue; full rationale in `service/AGENTS.md`, Channel Transports)
- `KafkaTransportTest.testPipelineSendEnqueues` — correct enqueue-only test pattern

## 14. send(ByteBuffer) Contract: Must Consume Caller's Buffer

`ByteTransport.send(ByteBuffer)` must advance the caller's buffer position to limit. This is the standard Java I/O contract (mirroring `OutputStream.write()` and `SocketChannel.write()`).

### Anti-Pattern ❌: Enqueue without consuming
```java
public void send(ByteBuffer data) {
    outbound.offer(data.duplicate()); // BUG: caller's position unchanged
}
```

### Correct Pattern ✅: Copy + consume
```java
public void send(ByteBuffer data) {
    var copy = BufferPool.getBuffer(data.remaining());
    copy.put(data);   // consumes: caller's position advances to limit
    copy.flip();
    outbound.offer(copy);
}
```

### Why This Matters
Without consuming the caller's buffer, repeated sends in a loop will enqueue the same data indefinitely. This caused silent protocol corruption in earlier implementations. (The legacy `duplicate()`-without-consume shape was the original bug; the current production shape consumes via the copy's `put`.)

## 15. Coverage Variance: Deterministic Pin Tests (D-55)

Real-socket E2E tests with wall-clock deadlines (`soTimeout` / `latch.await` /
read-timeout arms) cross the **TIMEOUT branch instead of the SUCCESS branch
under CI load** — so the covered-line set shifts between runs on byte-identical
code (CI 135283030509 → 135790202944: service 81.2 % → 80.8 % flipped the
Coverage Gate; stomp 83.3 % → 82.0 %). This is a MEASUREMENT coupling, not a
regression, and the fix is structural (root AGENTS.md, CI Workflow, D-55):

- **Pin both arms deterministically.** For every timing-flipping branch, a
  deterministic test exercises BOTH arms unconditionally — expired-deadline
  injection, closed/stalled peers, guaranteed-elapse budgets — so the
  covered-line set is stable regardless of which arm the E2E run takes.
- **Extend the existing test class.** A new test class is justified only where
  the branch has zero module coverage (the owner directive: do not grow the
  test count).
- **When the gate flips on byte-identical code:** diff the per-module %
  against the previous run's gate log — a module moving a few % with unchanged
  code is variance, not a regression: add pin tests for the flipping branches.
  Do NOT lower the floor (the ratchet only climbs) and do NOT widen budgets
  (Flake-Fix Discipline: classify before fixing).
- Reference effort: `doc/plans/coverage/WIP_COVERAGE.md` (the 14-module lift,
  2026-12-18/19) + the per-module `doc/REQUIREMENTS.md` entries.

## 16. Timing-Threshold Tests: Explicit Clock, Never Sleep Stimuli

A test that asserts a time-based branch (a threshold, a backoff, a staleness
window) is DECIDED by a ratio of wall-clock quantities — "the 60 ms aging
must exceed 9/8 × max(smoothed RTT, latest RTT)" — where both sides come
from `Thread.sleep`s. A sleep is only a **lower bound** on elapsed time:
under CI load the macOS/Windows overshoot (50 ms+, item 4 below) inflates
whatever the sleep "samples" (the RTT here), the threshold grows, and the
branch flips on ONE platform while passing locally (CI 136301938294:
`QuicLossDetectionTest.testTimeThresholdLossDetection` red on macOS, green
everywhere else — the sleep-stimulus margin was sized against machine
speed).

### Correct Pattern ✅: inject the clock, drive explicit timestamps
A package-private clock seam in the class under test (no public API
change, no behavior change — the default stays `System::nanoTime`), and
the test advances an `AtomicLong` with exact values. Zero sleeps, exact
expected values, deterministic on every platform:

```java
// Production: package-private seam (public no-arg delegates to System::nanoTime)
QuicLossDetection(LongSupplier clock) { this.clock = clock; ... }

// Test: every timestamp is explicit — no wall clock anywhere
var clock = new AtomicLong(0);
var ld = new QuicLossDetection(clock::get);
ld.onPacketSent(space, 0, true, 10);          // sent(0) @ 0 ms
clock.addAndGet(15_000_000L);                 // t = 15 ms — the RTT sample IS 15 ms, on every machine
ld.onAckReceived(space, 0, Set.of(0L), 0);
...
var lost = ld.detectLostPackets(space);
assertThat(lost).containsExactly(2L);         // exact, not isPositive()
```

The D-55 pin convention applies to the DETECTION ARMS too: exercise the
not-lost arm (loss-time candidate recorded) and the lost arm in the same
test, each at an explicit timestamp.

### When a sleep is still legitimate
A **guaranteed-elapse budget** where overshoot only helps: "sleep 500 ms
to make a 300 ms staleness window elapse" — the sleep can only make the
claim older, never younger (the upnp `stalePendingClaimIsReclaimedByTheNextEvent`
pin). The anti-pattern is a sleep whose SAMPLED VALUE feeds an assertion
ratio, or a sleep used as the synchronization itself.

- References: `QuicLossDetection` + `QuicLossDetectionTest` (web/http3 —
  the clock seam), `ControlPointFailedRetryTest` (iot/upnp — the
  guaranteed-elapse pin), root AGENTS.md Testing rules.

---

## 17. Wait Budgets Ride the Load Regime, Not the Suite Label

A test's wait budgets must outlast the regime its worker ACTUALLY runs in —
not a presumed "load-free micro-suite". A vthread-handoff micro-suite inside
a full-graph part-c worker runs under the documented 5–15 s virtual-thread
dispatch regime (a 3 min whole-machine stall has been observed, run
134701147783) plus JaCoCo in coverage runs: a per-call wait budget shorter
than the regime does not detect a hang, it fails under load. CI
136373492986: `PipelineByteTransportSpscHandoffTest`'s 5 s consumer budget
expired while the producer vthread was mid-stall and the test read the stall
as a lost wake (exactly one 1024-byte chunk short — the handoff code was
never at fault; the budgets were the defect).

### Correct Pattern ✅: budgets on the scale, latency pins against the budget
- The D-38 30 s scale applies to every test that waits on a vthread in a
  full-graph worker — micro-suite or E2E alike. Where one side must
  outlast the PEER's own budget, the D-39 90 s shape (a lockstep pair: a
  whole-machine stall burns BOTH budgets at once, so both sides ride 90 s).
- The class join backstop outlasts a single 90 s stall regime plus the
  run's remaining work (the 90 s latch / 120 s backstop upnp shape,
  applied per run size — 180 s for the 100k-iteration run).
- **Wake/interrupt latency pins assert against the BUDGET with regime
  headroom, not against a µs-scale local number.** A lost wake or a lost
  interrupt burns the full budget and reads indistinguishably from a
  genuine-but-slow wake (`−1` for both, timeout for both) — so the pin
  asserts `latency < budget − headroom` (e.g. `< 25 s` against a 30 s
  budget) rather than a "prompt" threshold the regime would break.

### The same discipline for stress counts
A stress loop's COUNT (N real-socket exchanges, N iterations) is a
MACHINE-LOAD parameter, sized to the pin's DEMONSTRATED strength — never
to machine load. Run 136453263455: the dns one-shot loop's 3000 real-
socket exchanges were the heaviest per-connection churn in its CI part,
and the machine-wide memory crisis that killed the worker was silently
amplified by the count — while the race the loop pins (D-16) fails pre-fix
at ~1 %/exchange (failures within the first ~100), so 500 exchanges
preserve ≈ 99.4 % pre-fix failure probability at 1/6 the churn. When a
churn-heavy loop is implicated in a machine-level failure (OOM, fd
exhaustion, port contention), resize the count to the pin's demonstrated
strength before touching budgets or floors — and record the strength
calculation in the class javadoc (the
`DnsOneShotTcpConnectRaceTest` shape).

- References: `PipelineByteTransportSpscHandoffTest` (service — the scaled
  budgets + the pin-against-budget shape; the class javadoc carries the
  run-136373492986 analysis), `DnsOneShotTcpConnectRaceTest` (network/dns
  — the machine-load count), root AGENTS.md Testing rule, §16 (the
  sibling rule for timing THRESHOLDS; this §17 is the rule for wait
  BUDGETS and stress COUNTS).

## 18. Multi-Hop Dispatch Chains: Drive the Logic, Don't Await the Round Trip

A test that awaits an EVENT requiring N sequential dispatches through the
service manager's event loop (client close → manager close/FIN → manager
EOF read → handler callback → listener) couples the assertion's fate to
N × machine-load dispatch latency. The dispatch regime under full-graph
load is 5–15 s per hop and has been observed at ~30 s per hop (CI
136515663532, macos: sibling E2Es pacing ~30 s per dispatch while the
pg teardown chain starved 90.09 s); the documented worst whole-machine
stall is 3 min (run 134701147783). NO fixed latch budget outlasts that:
the budget ladder (30 s → 90 s) starved on the SAME chain, on the SAME
platform, with a "correct" 90 s scale in between.

### Correct Pattern ✅: drive the logic under test through its public seam
Identify what the test actually verifies — usually the protocol
module's handler logic (state removal, ring close, listener fire,
session unlist), NOT the manager's dispatch machinery (which the
service module tests itself). Drive that logic from the test thread
through the handler's public entry point on the rig's real
channel/ring/session:

```java
client.disconnect(ctx);   // real client-side teardown (test thread)
// Drive the server-side removal DETERMINISTICALLY — the listener
// fires on THIS thread, no FIN round-trip through the manager:
for (var ch : server.clients()) {
    server.createChannelHandler().onDisconnect(ch);
}
assertThat(sessionDisconnected.await(30, TimeUnit.SECONDS)).isTrue(); // RACE FALLBACK
```

- The handler's first-caller-wins idempotency (`clients.remove` null
  guard / `active` CAS) makes the real background event (the FIN the
  client still sends) a no-op — exactly one of the drive or the manager
  dispatch fires the listener, so the assertion is deterministic in
  EITHER race outcome.
- The latch degrades to a race fallback (the manager already took the
  state: microseconds of work + one stall window) — the §17 scale still
  applies to that residual wait, but it is no longer load-bearing.
- The E2E stays E2E: real connect, real session, real teardown
  mechanics — only the load-coupled round trip stops being the
  assertion's fate.
- Verify the drive has teeth with a mutation check: neutralizing the
  handler's `onDisconnect` must turn the test red (the telnet arm of the
  136515663532 fix: red in 34 s).

- References: the six service-branch E2E
  `testSessionDisconnectRemovesClientState` tests (pg, mysql, redis,
  imap, smtp, telnet — the 136515663532 family fix; pg starved 30.02 s
  at the 30 s scale in run 134701147783 and 90.09 s at the 90 s scale
  in 136515663532), the upnp deterministic M-SEARCH response path (root
  AGENTS.md, D-38 — the same principle in a production core), §17 (the
  budget rule this one complements).

## 19. Receive -1 Is Ambiguous: Distinguish via isOpen(), and a Closed Ring Drains Before -1

A `ByteTransport.receiveWithTimeout` -1 means **timeout OR EOF** (the SPI
contract) — an endpoint that breaks its loop on -1 without the
`isOpen()` distinction turns a BETWEEN-CALLS close race into silent data
loss: the writer's final `onRead` + `close()` can land in the reader's
gap between calls (a vthread deschedule of milliseconds under full-graph
load — no 90 s stall required), the reader re-enters after the close, and
the pre-fix entry check returned -1 with the tail still buffered in the
ring — read as clean EOF, silently discarded (CI 136648972422: the
SPSC lockstep's 100kth 1024-byte chunk, the second shape of the
one-chunk-short signature after §17's budget shape). Two rules:

1. **Endpoints distinguish**: `if (n < 0) { if (!transport.isOpen())
   break; continue; }` — a -1 on a closed transport is the end (after the
   close drain); a timeout-while-open is a stalled peer/handoff — retry
   (bounded by the §17 backstop, which still catches a genuine hang).
2. **The transport drains a closed ring**: close latches eof, so buffered
   bytes are FINAL data — a re-entering reader gets them before the -1
   (fast-fail preserved: closed + empty ring returns -1 immediately, no
   timeout burn). `PipelineByteTransport.receiveWithTimeout` and the
   `ByteTransportStreamAdapter` read path carry this contract; pinned
   deterministically in `PipelineByteTransportEofTest`
   (`testCloseAfterBufferedDataDeliversThenEnds` + the adapter arm — the
   single-threaded onRead → close → receive shape needs no race to
   reproduce; the markEof variant never reached this path because markEof
   leaves `open` set).

- References: `PipelineByteTransportSpscHandoffTest` (the load-exposed
  lockstep; its consumer loop applies rule 1), `PipelineByteTransportEofTest`
  (the deterministic pins), service doc/REQUIREMENTS.md 2026-12-20 entry
  (the mechanism + evidence), §17 (the budget rule this one complements —
  the same failure signature, a different mechanism).

---

## Timeout Guidelines

These are MINIMUMS for unit / in-memory tests. **Service-branch E2E tests
follow the one 30 s policy scale (D-38)** — and the heavier 90 s scales where
a client-side detector must outlast the server's legitimate per-exchange
worst case (D-39) — see root AGENTS.md, CI Workflow:

| Operation | Minimum Timeout | Polling Interval |
|-----------|----------------|-----------------|
| Simple request/reply | 5 seconds | N/A |
| Connection establishment | 10 seconds | 50ms |
| Server-side processing | 15 seconds | 50ms |
| Message delivery (latch) | 3 seconds (latch) | N/A |
| Async counter read | 40×100ms (4s total) | 100ms |

## CI Runner Characteristics
1. **Parallel test execution**: 40+ modules test simultaneously → heavy CPU contention
2. **Virtual-thread delays**: 5-15 seconds under load
3. **JaCoCo overhead**: Coverage instrumentation slows every method call
4. **Platform scheduling variance**: macOS/Windows sleeps overshoot by 50ms+ — never let a sleep's sampled value feed an assertion ratio; drive explicit timestamps through a clock seam (§16)
