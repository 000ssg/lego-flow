# SSH Interop Compliance Fix — Plan

> Companion to [WIP.md](WIP.md) (live progress/decisions). This is the static plan; WIP.md is the moving log.
> Branch: `cleanup-protocols`. RFC library: [../rfcs/](../../rfcs/).

## 0. Why prior efforts cycled

1. **Phantom requirements**: "RFC 8701" (a TLS GREASE doc) was cited as mandating strict-KEX packet sizes (383/384-byte KEXINIT, fixed post-KEX sizes). No such requirement exists in any RFC.
2. **Tests verified the buggy implementation**: unit/integration tests were written against the broken wire format, so they "passed" while real interop failed — and `SshIntegrationTest` (lego↔lego) is currently failing 21/24 at HEAD for a real formatting bug (see WIP.md 🔬 REAL BUG #1).
3. **No freeze discipline**: each session re-derived the same findings, applied, then reverted under pressure from stale docs.

**New discipline:**
- Ground truth = stored RFC text + **empirical OpenSSH wire captures** (non-RFC extensions).
- A fix is **FROZEN** only after: (a) RFC-correct OR (b) proven necessary against a reference implementation, AND (c) lego↔lego + lego↔ref run green.
- Frozen fixes live in the registry (WIP.md → eventually FINDINGS.md). Frozen = no re-evaluation.
- Interop tests are the acceptance gate; unit tests are re-aligned **after** interop is green.

## 1. Ground truth sources

| Source | Use |
|--------|-----|
| `network/ssh/doc/specs/*.txt` (RFC 4253, 4252, 4254, 5656, 8731, 4419, 7748, 5647, 8439) | Normative wire formats |
| OpenSSH 8.9/10.3 `CHANGES` + source (`kex.c`, `sshconnect.c`) | Non-RFC extensions: strict KEX semantics, chacha20-poly1305, aes-gcm |
| Empirical captures (tcpdump / scripted hex dumps of real OpenSSH sessions) | Disambiguate behavior the docs leave implicit |

## 2. Interop matrix (the acceptance gate)

**Cells** (client × server), all on **port 2222**, one at a time:

| | OpenSSH sshd (docker, 8.9p1 Ubuntu) | OpenSSH sshd (local, 10.3p1) | lego SshServer (in-process) |
|---|---|---|---|
| **OpenSSH `ssh` CLI** | A2 (gate) | A2b (gate, version drift check) | C1 (target) |
| **Apache MINA client** (`SshOpenSShInteropTest`) | A3 (gate) | A3b | C2 (target) |
| **lego SshClient** | B1 (target) | B1b | B0 (lego↔lego — first smoke) |

- **A = gate**: reference↔reference must pass before any lego cell is trusted.
- **B = lego client fixes**, **C = lego server fixes**.
- Local-vs-docker runs are **separate sessions** (same port; teardown discipline in §6).

### Test case set (identical across all cells)
1. TCP connect + version exchange (assert `SSH-2.0-...`)
2. KEX completion (assert NEWKEYS both ways; for strict KEX: sequence reset)
3. Service request/accept
4. Password auth success + wrong password + wrong user
5. Exec `echo hello` → stdout contains `hello`
6. Exec exit status (`exit 42` → 42)
7. Large output (10 KB) and binary data round-trip
8. Multiple channels / concurrent connections (5)
9. Reconnect + clean disconnect
10. Strict KEX variant: same set with `kex-strict-c-v00` advertised (client) / `kex-strict-s-v00` (server) — parameterized, see §5

CLI cells (A2, C1) run via a scripted harness (`interop-tests/.../ssh-interop.sh` or JUnit ProcessBuilder wrapper) with known-answer assertions on output/exit codes. Key auth via generated keypair (no sshpass dependency).

## 3. Phase A — Validate the gate (no lego code changed)

1. **A0. Server provisioning**: add `sshd` service to `interop-tests/docker-compose.core.yml` (image `interop-tests-sshd:latest`, built from `interop-tests/docker/sshd/Dockerfile`; user legoflow/legoflow; expose 2222:22). Verify `legoflow` login works via `ssh` CLI with password **and** pubkey.
   - Also prepare local 10.3 server: ensure a `legoflow`-equivalent login (or parameterize user/pass per run).
2. **A2. OpenSSH CLI ↔ docker OpenSSH**: run the 10-case set. Must pass. (Proves harness + server + port discipline.)
3. **A3. MINA ↔ docker OpenSSH**: run existing `SshOpenSShInteropTest` (interop-tests module, `interop-rest` group) against the same server. Must pass. If it fails → fix the **test harness** (not lego code) until green; record discrepancies as findings.
4. **A4. Record gate results** in WIP.md (per cell: pass/fail, OpenSSH version, strict KEX on/off).

**Exit criteria for A**: A2 and A3 green on docker server; results logged.

## 4. Phase B — lego client ↔ OpenSSH server (and lego↔lego smoke B0)

Sequential, one fix at a time; each fix: RFC-check → apply → B0 (lego↔lego) → B1 (vs OpenSSH) → freeze if green.

1. **B0/B1.1 — FREEZE-F1: KEX_ECDH_INIT/KEXDH_INIT wire format** (WIP.md 🔬 REAL BUG #1): `type + string Q_C` only (no payload_len, no kex_algo, no nested length). Also fix the KEXDH (DH group) INIT variant if it has the same defect (check `SshTransport` DH path).
   - Verify: SshIntegrationTest lego↔lego KEX passes; lego client completes KEX vs OpenSSH (tcpdump capture compared to OpenSSH client capture: KEX_ECDH_INIT = 37 bytes for curve25519).
2. **B1.2 — KEXINIT**: normal padding per RFC 4253 §6 (drop all 383/384-byte padding logic); cookie 16 bytes; `first_kex_packet_follows=false`; ext-info-c in **extensions** field (not kex list); strict flag in kex list is OK **only as a flag** (negotiation must never select `kex-strict-*` as the KEX algorithm — harden `negotiate()`).
3. **B1.3 — KEXDH_REPLY parsing** (client): `type + string K_S + string Q_S + string sig`; host key blob parse; signature verification (ed25519) — confirm against OpenSSH reply capture.
4. **B1.4 — Exchange hash + key derivation** (RFC 4253 §7.2): `H = HASH(V_C || V_S || I_C || I_S || K_S || e || f || minSSH)`; derive A..F with `HASH(K || H || letter || session_id)`; compare derived keys byte-for-byte with a Python reference computation from a real capture (method proven in prior sessions).
5. **B1.5 — Cipher/MAC + AEAD**: first negotiated pair: prefer `aes128-gcm@openssh.com` (drop chacha20 from the default client list until Phase B-extra) — GCM nonce per OpenSSH `kex.c` (fixed 4-byte invocation counter || 8-byte block counter, little-endian counter); sequence numbers: **reset only if strict KEX negotiated** (RFC 4253: never reset; non-standard strict: reset on NEWKEYS).
6. **B1.6 — Auth**: USERAUTH password flow vs OpenSSH (RFC 4252 §5.2): `partial success` loop, service="ssh".
7. **B1.7 — Channels**: session open, exec, exit-status request, data transfer, window handling (RFC 4254).
8. **B1.8 — Strict KEX run**: enable strict flag, verify sequence reset + ordering rules against OpenSSH (see §7 open questions re: exact OpenSSH semantics — verify empirically).

**Exit criteria for B**: lego client passes the full 10-case set vs docker OpenSSH (non-strict) and vs lego server (B0); strict variant passes or is explicitly documented as unsupported (flag removed from client list).

## 5. Phase C — lego server ↔ reference clients

1. **C1. OpenSSH CLI ↔ lego SshServer**: full set. Expected problem areas: server KEXINIT content (kex list, host key list, cipher list — server must offer what lego implements), KEX_ECDH_INIT parse (HEAD parse is RFC-correct — keep), KEX_ECDH_REPLY build (signature over H with ed25519), NEWKEYS ordering, cipher direction (S2C vs C2S), MAC direction, auth request parsing, channel/exec/exit-status handling, disconnect messages.
2. **C2. MINA ↔ lego SshServer**: same cases; MINA is stricter on some details (e.g., userauth partial-success semantics, keepalive) — treat MINA failures as findings even if OpenSSH passes.
3. Each fix frozen with the same protocol (§0).

**Exit criteria for C**: full set green for both reference clients, strict and non-strict variants.

## 6. Port 2222 discipline (applies to every interop run)

```bash
# pre-run
nc -z 127.0.0.1 2222 && { echo "PORT BUSY — abort"; exit 1; }
# run (docker OR local, never both)
# post-run (ALWAYS)
docker stop sshd-test 2>/dev/null; kill <local-sshd-pid> 2>/dev/null
nc -z 127.0.0.1 2222 && { echo "PORT STILL BUSY — investigate"; }
```

## 7. Phase D — Re-align unit/integration tests (AFTER B+C green)

1. `SshIntegrationTest` (lego↔lego) must pass; **parameterize** KEX variants: `@ParameterizedTest` over {ecdh-p256, curve25519} × {strict, non-strict} × {aes-gcm, chacha20} — tests must be **invariant to implementation defaults** (user directive 2026-11-30).
2. Delete/convert the ~40 one-off debug/capture test classes and all `tmp/*.py` + `src/test/resources/*.py` scratch (keep only what becomes a regression test in `doc/plans/claude-fixes/captures/`).
3. Remove **all** `System.err`/`System.out` debug prints from main code (SshTransport, SshTransportCodec, ciphers) — use SLF4J `debug`.
4. Reconcile docs: `FINDINGS.md` → freeze registry (verified fixes only, cite RFC sections / capture files); archive old `network/ssh/WIP.md` and `doc/WIP.md` (pointers to this WIP.md); update `doc/REQUIREMENTS.md` + `doc/ARCHITECTURE.md` + README per project rules.
5. Add wire-format unit tests from the frozen captures (KEXINIT, KEX_ECDH_INIT 37 bytes, NEWKEYS, GCM packet) with hex fixtures in `src/test/resources/`.

## 8. Execution discipline (per user directive)

- Small portions; **update WIP.md after every meaningful step** (finding, decision, result, freeze).
- Every fix attempt recorded with: symptom → hypothesis → evidence (RFC §/capture) → action → result.
- Commit per frozen fix with `Co-Authored-By: AI assistant`; update REQUIREMENTS.md/ARCHITECTURE.md per project rules; **no push**.
- If a "fix" conflicts with a FROZEN entry → do NOT apply; log the conflict in WIP.md.

## 9. Open questions (resolve during execution, record resolutions in WIP.md)

1. **Strict KEX exact semantics** (OpenSSH 8.9 CHANGES): which messages are blocked pre-KEXINIT-completion? Does OpenSSH reset sequence numbers on *rekey* only or also first KEX? → verify empirically (captures with `ssh -v`/tcpdump, strict on vs off).
2. **Compressed EC points**: RFC says MAY. Does OpenSSH 8.9 actually reject? (FINDINGS.md claims yes; RFC says legal.) → empirical test; if OpenSSH rejects, document as server quirk and keep sending uncompressed.
3. **Client default cipher list**: does lego implement chacha20-poly1305 adequately? (Prior sessions: MINA tag mismatch.) Until proven, client list = aes128-gcm only.
4. **SshServer host key**: ed25519 only? OpenSSH 10.3 client is fine with ssh-ed25519. Confirm server KEXINIT advertises only what's implemented.
5. **interop-rest CI group**: currently disabled; decide whether SSH interop gets its own label-gated CI run (follow-up, not blocking).
