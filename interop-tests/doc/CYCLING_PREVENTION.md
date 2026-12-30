# SSH Fix Cycling — Root Causes and Guardrails

The lego-flow SSH interop effort (Oct–Dec 2026) spent several weeks
re-diagnosing the *same* symptoms repeatedly: KEXINIT "padding errors",
GCM "tag mismatch", chacha20-poly1305 "packet corrupt", userauth loops.
Each fix cycle produced a plausible new theory, a code change, and a
regression. This document records **why the cycling happened** and the
**guardrails** that ended it. The effort is complete: the full 48-cell
interop matrix passes and the unit suite is green; the formulas below are
frozen.

## Why it cycled

1. **Unverified findings from another agent.** Part of the diagnosis was
   done by a tool other than Claude Code, whose "findings" were written
   into tracking docs with the same confidence as verified facts. Several
   were wrong in ways only source-level evidence could expose.
2. **A fabricated citation.** A "RFC 8701" reference was cited to justify
   a 383-byte padded KEXINIT for strict KEX. RFC 8701 is a TLS document;
   the claim was never checked against the cited text. The resulting
   padding "fix" broke ordinary KEXINIT framing.
3. **Wrong formulae stated as conclusions.** An incorrect AES-GCM nonce
   construction ("IV verbatim every packet", "be32 counter in the last 4
   bytes") and stale SSH message numbers (46/81 instead of 50/90-99) were
   recorded without being derived from OpenSSH source or captures.
4. **Multiple conflicting tracking docs.** At least three documents
   (an older FINDINGS.md, WIP notes, module docs) each asserted
   authority. Fixes followed whichever was read most recently, so
   earlier corrections were silently reversed.
5. **No validity gate.** Changes were validated with round-trip tests
   (encode→decode in the same codebase), which pass even when the wire
   layout is wrong — so "green tests" repeatedly signalled a non-fix.
6. **Debug clutter.** Capture/analysis scripts accumulated in
   `src/test/resources` and `tmp/`, so canonical evidence was hard to
   find and non-canonical artefacts were mistaken for it.

## Guardrails (now in place)

| # | Guardrail | Where |
|---|-----------|-------|
| 1 | **FREEZE registry** — every protocol formula (AEAD padding, GCM nonce, CTR counter placement, chacha seqnr nonce, KEX message numbers, KEXINIT padding, exit-status ordering, ...) is frozen (FREEZE-F1..F13) with its proof. Changing a frozen formula requires new capture evidence *and* a registry update. | `network/ssh/doc/plans/claude-fixes/WIP.md` |
| 2 | **Canonical verified-fix registry** — `network/ssh/FINDINGS.md` was re-baselined (2026-12-04) as the single verified-fix list; the 2026-11-28 version (ISSUE-1/2/3) is explicitly **retracted** and must not be applied. | `network/ssh/FINDINGS.md` |
| 3 | **Golden vectors** — captured real OpenSSH bytes are pinned in unit tests (e.g. `ChaCha20Poly1305GoldenTest`). Round-trip tests are necessary but never sufficient. | `network/ssh/src/test/java/...` |
| 4 | **Validity gate** — a formula is only applied after verification against (a) actual RFC text in `network/ssh/doc/specs/`, (b) OpenSSH 8.9p1 source (`V_8_9_P1`), and (c) live captures. The docker `sshd-interop` (127.0.0.1:2222) and `sshd-dd` (2225, `LogLevel=DEBUG3`) containers are the standing capture environment. | this project |
| 5 | **Single source of truth** — `WIP.md` is the only tracking document; historical fix narrative lives only in `doc/REQUIREMENTS.md` (append-only). README/ARCHITECTURE/COMPLIANCE describe current state only. | repo-wide |
| 6 | **Completion gate = the matrix** — the 48-cell matrix (OpenSSH 8.9p1 ↔ lego ↔ MINA 2.14, all directions × ciphers/kex/host keys) is the definition of done, plus the 861-test `network/ssh` unit suite. CI holds the four lego-flow cells continuously (see `ci-groups.md`); the rest is documented local-only periodic verification. | `.github/workflows/ci.yml`, `scripts/ssh-interop.sh` |
| 7 | **Treat external findings as unverified claims** — results from any other agent/tool (including past sessions of this one) are hypotheses: re-derive them against source and captures before applying, and never cite a document/spec number without opening it. | working practice |

## Rule of thumb

If a fix would be described with "the docs say", "the agent reported", or
"it should be", it is not ready. If it is described with "line N of
`packet.c` at `V_8_9_P1` shows X; the capture shows Y; the golden vector
asserts Z" — it is ready to freeze.

## A second instance: the http3 wire suite (2026-12-26)

The http3 interop effort (C6a: lego client ↔ aioquic h3 server) is the
same root cause seen at **authoring** time instead of fix time. Four spec
deviations shipped in the live QUIC/QPACK path, and the 550-test unit
suite caught none of them until the live interop:

| # | Deviation | Spec | Why the unit suite missed it |
|---|-----------|------|------------------------------|
| 1 | ACK range gap off-by-one: code computed `gap = prevSmallest − curLargest − 1`; the spec requires `gap = prevSmallest − curLargest − 2` ("the number of packets in the gap is one higher than the encoded value") | RFC 9000 §19.3.1 | **Round-trip self-consistency** — `buildAckRanges` (encode) and `expandAckRanges` (decode) shared the same formula, so every round-trip passed. aioquic's `pull_ack_frame` rejected the range ("negative packet number" → `FRAME_ENCODING_ERROR`) — the only oracle that saw it |
| 2 | Section Acknowledgment sent after EVERY decoded header block; the spec requires it only when the declared Required Insert Count is non-zero | RFC 9204 §4.4.1 | **The spec's conditional was not modeled** — the decoder API made the ack unconditional to write, and no test asserted the *absence* of an ack for an all-static section. Strict peers (aioquic/pysquic) close with `QPACK_DECODER_STREAM_ERROR` (0x202) |
| 3 | QPACK static-table entries 52–98 were draft-era, not the exact final table | RFC 9204 Table 4 | **The test's source of truth was the implementation's** — the unit test re-asserted the table the code had transcribed from the same old draft |
| 4 | (A version question that verification resolved as **no drift**) — an earlier analysis claimed the live path followed "the newer QUIC draft" with error-code renumbering vs the pinned final RFC. The pinned spec refuted it: the pinned `rfc9000.txt` IS the final RFC 9000 (May 2021), both stacks negotiate 0x00000001 = that same revision, and its error table (`FRAME_ENCODING_ERROR` 0x07 — the live close code) matches lego's enum and aioquic 1.10 exactly. The real delta is out of scope: aioquic ALSO implements RFC 9369 (QUIC v2, 0x6B3343CF — two-bit key phase, v2 long-type bits), a different negotiated version, never used in the runs and not implemented by lego | RFC 9000 / RFC 9369 | **The analysis itself was assumed, not verified** — "the final uses 0x04" was recalled, not checked against the pinned table (CYCLING_PREVENTION guardrail 7 applies to this agent's own earlier findings too). The version-match check caught it before it was written into the docs |

The guardrails above (evidence gate, golden vectors, round-trips-not-proof)
were written for FIX work; the http3 case shows they apply to AUTHORING
and to the unit suite itself. The standing rules are now in the root
`AGENTS.md` ("Wire Format Golden-Pin Discipline (http3 lesson)"): every
wire layout has a golden pin whose expected value is independent of the
implementation's source of truth; the spec revision the live path follows
is stated and version-matched before any interop run (the http3 check
found no drift — both stacks on the final RFC 9000 — and refuted the
earlier unverified "draft" claim); and where the reference implementation
ships a parser, that parser is in the evidence chain — not just the live
rig.
