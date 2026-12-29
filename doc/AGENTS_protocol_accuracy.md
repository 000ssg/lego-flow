# Protocol Accuracy Rules

Load when writing protocol interop tests, debugging wire format issues, or verifying RFC compliance.

> **Root AGENTS.md**: See [../AGENTS.md](../AGENTS.md) for project-wide conventions.

---

## 1. Verify Enum Codes Against RFC

When tests reference enum values by numeric code, always verify against the actual RFC specification.

**Example**: Telnet option code 34 is LINEMODE (RFC 1143), not 32. Code 32 is unassigned.

```java
// BAD: Wrong code
assertThat(TelnetOption.fromCode(32)).isEqualTo(TelnetOption.LINEMODE);

// GOOD: Verify against RFC
assertThat(TelnetOption.fromCode(34)).isEqualTo(TelnetOption.LINEMODE);
```

## 2. Byte-to-Integer AssertJ Comparison

AssertJ's `isEqualTo()` fails when comparing `byte` to `int` due to strict type matching.

```java
// BAD: AssertJ strict type comparison fails (byte 24 ≠ Integer 24)
assertThat(msg[2]).isEqualTo(24);

// GOOD: Promote byte to unsigned int
assertThat(msg[2] & 0xFF).isEqualTo(24);
```

## 3. Protocol Handler Suboptions

Protocol handlers that process subnegotiation data require actual data bytes. An empty list returns null.

```java
// BAD: Empty list → handler returns null
byte[] response = handler.handle(List.of());

// GOOD: Include suboption type (SEND = 1)
byte[] response = handler.handle(List.of(1));
```

## 4. NAWS Data Format (Telnet)

NAWS (RFC 1073) carries exactly 4 bytes: `colsHi, colsLo, rowsHi, rowsLo` (big-endian).

```java
// BAD: 5 elements → cols=0
handler.handle(List.of(0, 0, 132, 0, 50));

// GOOD: Exactly 4 bytes (132 cols, 50 rows)
handler.handle(List.of(0, 132, 0, 50));
```

## 5. VT100 SGR Color Mode

SGR codes 30-37 set foreground COLOR INDEX (0-7), not the SGR mode.

```java
// BAD: fgMode is 0 (8-color mode), not the SGR code
t.feed("\u001b[31m");
assertThat(t.currentAttr().fgMode()).isEqualTo(31);

// GOOD: Check color index via foreground()
t.feed("\u001b[31m");
assertThat(t.currentAttr().foreground()).isEqualTo(1);  // red = index 1
assertThat(t.currentAttr().fgMode()).isEqualTo(0);  // 0 = 8-color
```

## 6. VT100 vs DEC Extension SGR Codes

VT100 only supports SGR 7 for reverse video. SGR 52 (Enable Image) is a DEC extension.

```java
// GOOD: VT100 reverse video
t.feed("\u001b[7m");
assertThat(t.currentAttr().reverse()).isTrue();
```

## 7. CSI DeleteLine Semantics

CSI `1M` (DL) deletes the line at cursor position and shifts lines BELOW upward. It does NOT clear the line.

```java
// GOOD: DL shifts content from below up
t.feed("\u001b[1M");
assertThat(lines.get(1)).contains("C");  // Row 2 now has "C" from row 3
```

## 8. SSH Version Byte Count

The SSH version string `"SSH-2.0-legoflow_1.0\r\n"` is 22 bytes: 20 chars + 2 (CR LF).

```java
assertThat(wire).hasSize(22);
```

## 9. Cursor Motion Math

CUU/CUD are RELATIVE movements. Verify starting position after prior movements.

```java
// Cursor starts at row 1, moves down 5 → row 6, moves up 3 → row 3
t.feed("\u001b[5B"); // row 6
t.feed("\u001b[3A"); // row 3
assertThat(t.cursor().row()).isEqualTo(3);
```

## 10. ByteBuffer Reuse Without Clear

Protocol handlers reuse `ByteBuffer` instances. After `flip()` and reading, call `clear()` before reuse.

```java
// BAD: buffer position at limit — readFully() reads zero bytes
buf.flip();
byte[] data = new byte[8];
buf.get(data);
readFully(buf);  // does nothing!

// GOOD: clear before reuse
headerBuf.clear();
readFully(headerBuf);
```

## 11. Protocol Flow Listener Pattern

Every protocol module provides a lightweight flow listener for testing and debugging. The listener type is PER-MODULE (`AmqpEventListener`, `StompEventListener`, `MqttEventListener`, …) — there is no shared `ProtocolEventListener` interface. Common shape:

```java
// Module listener: per-connection identity + detail, NO_OP constant + noOp()
public interface StompEventListener {
    enum EventType { SESSION_CONNECTED, SESSION_DISCONNECTED, MESSAGE_DELIVERED, /* … */ }
    void onEvent(EventType type, String sessionId, String detail);
    static StompEventListener noOp() { return NO_OP; }
    StompEventListener NO_OP = (type, id, detail) -> {};
}

// Container: fire at protocol transitions, not hot path
container.setListener(listener); // null = no-ops
```

**Rules**:
- Zero overhead when disabled (no `if (listener != null)` in hot path)
- Fires at protocol transitions only (connection start, session create, etc.)
- Never in the hot data path (frame reads/writes)
- Provide factory methods for latch-based testing (see below)

**Factory methods** — `latchOnFirst` exists in EVERY module's listener; the two ID-specific factories exist in stomp (by `sessionId`) and mqtt (by `clientId`) — check the module's listener before assuming them:

```java
// Single-connection tests (universal): latch fires on first matching event
var listener = StompEventListener.latchOnFirst(latch, EventType.SESSION_CONNECTED);

// ID-specific tests (stomp/mqtt): latch fires only for the given connection ID
var listener = StompEventListener.latchOnConnection(latch, EventType.SESSION_CONNECTED, "session-1");

// Multi-connection tests with map (stomp/mqtt): dispatch events to per-connection latches
var latchMap = Map.of("session-1", latch1, "session-2", latch2);
var listener = StompEventListener.latchOnConnections(latchMap, EventType.SESSION_CONNECTED);
```

Modules whose listener lacks the ID-specific factories (AMQP): filter by the connection ID in a custom lambda listener instead.

**When to use which**:
- `latchOnFirst` — simple single-connection tests where you just need to wait for an event
- `latchOnConnection` — when you know the connection ID in advance (in-memory tests, manual connection injection)
- `latchOnConnections` — multi-connection tests with a map of IDs (TCP tests with tracked IDs, in-memory multi-client tests)

**Reference**: `StompEventListener` / `MqttEventListener` (all three factories); `AmqpEventListener` in `messaging/amqp/` (`latchOnFirst` only — see `messaging/amqp/AGENTS.md`, AMQP-Specific Testing).

## 12. Rule

**All interop test assertions must be verified against the actual RFC or specification document, not guessed from implementation. When in doubt, capture and compare the reference server's actual protocol bytes.**

## 13. Golden Pins for Wire Formats (the http3 lesson)

Every wire layout (varint, frame, header, key schedule, header block)
needs at least one test whose expected value comes from an **independent
source of truth** — the spec text, captured reference bytes, or the
reference implementation's parser. A same-codebase encode→decode
round trip passes when BOTH halves share the same wrong convention, so it
proves self-consistency, not spec conformance (the http3 ACK range
off-by-one survived a 550-test suite because encoder and decoder
computed the same wrong gap).

**The three failure shapes** (all in the http3 C6a effort — see
`interop-tests/doc/CYCLING_PREVENTION.md`, "A second instance"):

1. **Round-trip self-consistency** — encode and decode share the bug.
   Fix: pin the spec's formula directly on the encoder's output.
2. **Test's source of truth = implementation's** — the test transcribes
   the same (possibly draft-era) document the code was written from, so
   both are wrong together. Fix: the test cites the pinned spec section
   and the expected value is transcribed from THAT section.
3. **Missing independent parser in the evidence chain** — the only oracle
   is the live interop rig, which runs last. Fix: where the reference
   implementation ships a parser, one test feeds our bytes to it (or
   asserts the spec's error on our deliberately-wrong bytes).

**Pattern** (from `web/http3`'s `QuicUdpEndpointTest`):

```java
// BAD: round trip — shares the bug with the decoder
var ranges = QuicUdpEndpoint.buildAckRanges(acked);
assertThat(QuicUdpEndpoint.expandAckRanges(encode(ranges)))
        .containsExactly(acked);  // passes even when the gap formula is wrong

// GOOD: golden pin — the spec's formula applied directly, cited in the name
// RFC 9000 §19.3.1: "largest = previous_smallest - gap - 2"
var ranges = QuicUdpEndpoint.buildAckRanges(new TreeSet<>(List.of(9L, 5L, 0L)));
assertThat(ranges).containsExactly(
        new QuicFrame.AckRange(0, 0),  // first range: no gap field
        new QuicFrame.AckRange(2, 0),  // gap 9-5-2=2, length 0 (single pn)
        new QuicFrame.AckRange(3, 0)); // gap 5-0-2=3, length 0
```

**Version match before interop**: the pinned spec in `doc/specs/` must
name the exact revision (final RFC or draft number), the module docs must
state which revision the LIVE path follows, and where they differ the
deltas are listed. "Both sides agree" is not "both sides are the pinned
spec." The http3 check found no drift — both stacks negotiate the final
RFC 9000 (0x00000001), the same revision pinned in `doc/specs/`, and its
error table (`FRAME_ENCODING_ERROR` 0x07) matches both stacks; the
reference's extra RFC 9369 (QUIC v2, 0x6B3343CF) support is a different
negotiated version, out of scope. (The check also refuted an earlier
unverified "draft" claim — recall the revision, then open the pinned
text.)
