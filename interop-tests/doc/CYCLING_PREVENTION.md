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
| 4 | **Validity gate** — a formula is only applied after verification against (a) actual RFC text in `network/ssh/doc/rfcs/`, (b) OpenSSH 8.9p1 source (`V_8_9_P1`), and (c) live captures. The docker `sshd-interop` (127.0.0.1:2222) and `sshd-dd` (2225, `LogLevel=DEBUG3`) containers are the standing capture environment. | this project |
| 5 | **Single source of truth** — `WIP.md` is the only tracking document; historical fix narrative lives only in `doc/REQUIREMENTS.md` (append-only). README/ARCHITECTURE/COMPLIANCE describe current state only. | repo-wide |
| 6 | **Completion gate = the matrix** — the 48-cell matrix (OpenSSH 8.9p1 ↔ lego ↔ MINA 2.14, all directions × ciphers/kex/host keys) is the definition of done, plus the 861-test `network/ssh` unit suite. CI holds the four lego-flow cells continuously (see `ci-groups.md`); the rest is documented local-only periodic verification. | `.github/workflows/ci.yml`, `scripts/ssh-interop.sh` |
| 7 | **Treat external findings as unverified claims** — results from any other agent/tool (including past sessions of this one) are hypotheses: re-derive them against source and captures before applying, and never cite a document/spec number without opening it. | working practice |

## Rule of thumb

If a fix would be described with "the docs say", "the agent reported", or
"it should be", it is not ready. If it is described with "line N of
`packet.c` at `V_8_9_P1` shows X; the capture shows Y; the golden vector
asserts Z" — it is ready to freeze.
