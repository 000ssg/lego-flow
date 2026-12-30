# SSH Interop Fixes — WIP

> **SINGLE SOURCE OF TRUTH** for the SSH interop fix effort (branch `cleanup-protocols`).
>
> **Rules:**
> 1. Record every finding/decision here BEFORE acting. Frequent updates — this file is the resume point.
> 2. A fix verified against a reference implementation (OpenSSH) is **FROZEN**. Never re-evaluate a frozen fix; changing one requires a new decision entry with evidence.
> 3. On resume: read **Current State** → **Next Step**, then work from the Progress Log (newest first).
> 4. Keep this file compact. When a fix is frozen, move it to `../../FINDINGS.md` (freeze registry) and prune it from here.

## Overall Task (given 2026-11-30)

Fix lego-flow SSH (client AND server) to be fully compliant with reference implementations, using interop tests:
- Reference **clients**: OpenSSH `ssh` CLI (local 10.x) **AND** Apache MINA SSHD (per user extension 2026-11-30: both, for higher compliance quality).
- Reference **server**: OpenSSH sshd — two options: **local** 10.x or **docker image** (`interop-tests-sshd:latest`). Both bind **port 2222** → runs must be separated/cleaned between.
- **Test validity gate**: the same interop tests MUST pass between reference↔reference (OpenSSH client ↔ OpenSSH server) before being trusted with lego-flow on one side.
- Once interop succeeds: correct the **unit tests** so lego client ↔ lego server gets equivalent coverage.
- Previous efforts cycled (same findings → same fixes → reverted). Investigate, accumulate the REAL fixes, FREEZE them.
- Execute in small portions; record execution conditions here; update frequently.

## Execution Conditions (verified 2026-11-30)

| Item | Value |
|------|-------|
| Machine | macOS (darwin), user sergey.sidorov |
| Local OpenSSH | `OpenSSH_10.3p1, LibreSSL 3.3.6` — client `/usr/bin/ssh`, server `/usr/sbin/sshd` |
| Docker | running; images exist (containers stopped): `interop-tests-sshd:latest` (container `sshd-strict`), `linuxserver/openssh-server` (`test-sshd`), `ssh-server-no-strict` (`ssh-interop-server`) |
| Port 2222 | currently **free**; SHARED resource between local sshd and docker — only ONE at a time |
| Branch | `cleanup-protocols` (work stays here; no push without user) |
| JDK/build | JDK 25; dual Maven+Gradle builds; module `network/ssh` |
| Context budget | local LLM — small execution portions; keep WIP.md as cheap resume point |

Key commands:
```bash
# SSH module unit tests (no external deps)
cd network/ssh && mvn test -pl . 2>/dev/null || mvn -f network/ssh/pom.xml test

# Build (pre-approved)
mvn install -DskipTests -pl '!benchmarks'

# Local OpenSSH server on 2222 (password legoflow/legoflow must exist)
/usr/sbin/sshd -D -p 2222 &   # stop: kill %1; ALWAYS verify port free before/after

# Docker OpenSSH server on 2222
docker compose -f interop-tests/docker-compose.core.yml up -d sshd   # CHECK: service not in core.yml yet — see D3
docker stop sshd-strict; docker run -d --name sshd-tmp -p 2222:22 interop-tests-sshd:latest
# OpenSSH client
ssh -o StrictHostKeyChecking=no -p 2222 legoflow@127.0.0.1   # password: legoflow
```

## Current State (2026-12-04)

- **DONE**: full interop matrix green — **48/48 cells** (OpenSSH 8.9p1 client ↔ lego server, lego client ↔ OpenSSH server, lego client ↔ MINA 2.14 server, lego client ↔ lego server, MINA client ↔ lego server; ciphers chacha20-poly1305 / aes128-192-256-ctr / aes128-256-gcm; MACs ETM + legacy hmac-sha2-256; KEX curve25519 + ecdh-sha2-nistp256; host keys rsa-sha2-512 + rsa-sha2-256).
- **DONE**: all temporary interop diagnostics removed from `SshTransport` / `SshTransportCodec` / `ChaCha20Poly1305`; module suite **861 tests, 0F/0E/0S** (incl. `SshOpenSshClientInteropTest` 30/30 against live OpenSSH).
- **DONE**: `network/ssh/FINDINGS.md` re-baselined as the verified-fix freeze registry (the 2026-11-28 cycling-era version with the unretracted "RFC 8701" claims is replaced; retractions documented there).
- Working tree: uncommitted fix batch (this round) — see Progress Log 2026-12-04.

## Next Step

Fix effort COMPLETE for the stated task (all directions, all reference implementations, bugs fixed and frozen). Open follow-ups, none blocking:
1. Push the branch when the user says so (NEVER auto-push).
2. `interop-tests` MINA test (`SshOpenSShInteropTest`) could be extended with the same 48-cell matrix as CI-gated interop (needs `run-interop` label).
3. Add ECDSA *verification* support to `HostKeyAlgorithm` (currently sign/verify supports ed25519 + RSA-SHA2 only) so ECDSA host keys can be advertised honestly — separate feature, out of scope for the interop fix.

## Frozen Fixes Registry (verified vs reference → no re-evaluation)

Canonical table: `../../FINDINGS.md` (re-baselined 2026-12-04). Summary:

| # | Fix | Verified by |
|---|-----|-------------|
| F1 | KEX_ECDH_INIT = `type + string Q_C` only | RFC 5656/8731 + OpenSSH wire |
| F4 | Exchange hash + KDF bignum2 K | byte-verified vs OpenSSH signature |
| F5 | AEAD padding `packet_length % 16 == 0` | OpenSSH DISCONNECT capture |
| F6 | GCM nonce be64 tail counter | OpenSSL 3.x source + live decrypt |
| F7 | Client-preference-order negotiation | RFC 4253 §7.1 + MINA mismatch |
| F8 | No ssh-connection service request required | OpenSSH 8.9p1/10.3 wire |
| F9 | KEX messages 30/31 under strict KEX too | OpenSSH 8.9p1/10.3 wire |
| F10 | CTR low-64 counter + per-call re-init | OpenSSH 8.9p1 + MINA bytecode |
| F11 | Legacy sizing probe from live counter; no null on empty | live matrix, both directions |
| F12 | chacha20 seqnr nonce layout (bswap32 halves) | golden vectors vs captured OpenSSH bytes |
| F13 | Client honors SshClientConfig; honest host-key list | live matrix (pinned ciphers now negotiate) |

## 🔬 REAL BUG #1 (HEAD, lego↔lego AND lego↔OpenSSH): extra `payload_len` in KEX_ECDH_INIT

- **Symptom**: `SshIntegrationTest` (in-process lego client ↔ lego server) fails 21/24 at **clean HEAD** with `Server disconnected: key exchange failed: Only uncompressed EC points are supported`.
- **Root cause** (`SshTransport.buildKexInitMessage` at HEAD): client builds `type + [payload_len:4] + [pub_len:4] + point`. RFC 5656 format is `type + string Q_C` = `type + [Q_C_len:4] + point`. The extra `payload_len` field makes the server's `readBinary` treat `[pub_len:4][point:65]` (69 bytes) as Q_C → decoded "point" starts with `00 00 00 45` → ECDH decode rejects (no 0x04 prefix).
- **Fix (candidate FREEZE-F1)**: `buildKexInitMessage` = `type + [Q_C_len:4] + Q_C` (for curve25519: 37 bytes total; for ECDH P-256: 70 bytes total). Server-side HEAD parse (`readBinary` → raw point) is ALREADY RFC-correct — keep it. Working-tree nested unwrap is WRONG — do not restore.
- **Evidence**: SshIntegrationTest stack at HEAD (2026-11-30); RFC 5656 §3.1 stored text.
- Working-tree changes stashed as `stash@{0} "mid-debug SshTransport changes (2026-11-30 session)"` — NOT to be restored wholesale; only the KEXINIT-normal-padding part may be reconsidered, but 383-byte padding is now disbelieved (RFC 8701 fabrication).

## ⚠️ CRITICAL FINDING (2026-11-30): "RFC 8701" citations are FABRICATED

- **RFC 8701 = "Applying GREASE to TLS Extensibility" — a TLS document, NOT SSH.** Verified via datatracker.ietf.org/doc/rfc8701/
- Therefore ALL module claims "per RFC 8701" (in `FINDINGS.md`, `doc/WIP.md`, `SshTransport.java`, `KexInit.java`, `SshTransportCodec.java`, and 5+ test classes) are unfounded:
  - "KEXINIT must have packet_length=384 / 383-byte payload" — NO SUCH REQUIREMENT EXISTS in any RFC
  - "fixed 304/384-byte post-NEWKEYS packets" — NO SUCH REQUIREMENT
  - ssh-ed25519 "per RFC 8701" in compatibility matrix — also wrong (ed25519 host key is OpenSSH's PROTOCOL.ed25519, not an RFC)
- **Strict KEX (`kex-strict-c/s-v00@openssh.com`) is a NON-STANDARD OpenSSH extension.** Its behavior must be derived from OpenSSH source/behavior, not from a phantom RFC.
- **Root cause of the cycling identified**: phantom requirements implemented → interop still failed (other real bugs) → failure misdiagnosed as "wrong value of phantom requirement" → revert/re-apply cycle.
- **Consequence**: every "RFC 8701" claim must be re-verified against (a) the actual RFCs stored in `doc/specs/` (renamed from doc/rfcs 2026-12-30) (see below) and (b) empirical OpenSSH captures. The 383-byte KEXINIT padding is now SUSPECT and must be disproven/proven empirically.
- Action: RFC library created at `network/ssh/doc/rfcs/` with source URLs (per user directive: store RFCs in git, document original URLs).

## Verified Wire Formats (from actual RFC text, 2026-11-30)

- **RFC 5656 §3.1** (quoted verbatim): `SSH_MSG_KEX_ECDH_INIT` = `byte type` + `string Q_C` ONLY. **No kex_algo field.** → working-tree `buildKexInitMessage` (adds kex_algo string) is NON-COMPLIANT. **FROZEN-NEGATIVE**: never add kex_algo to KEX_ECDH_INIT.
- **RFC 5656 §3.1**: `SSH_MSG_KEX_ECDH_REPLY` = `byte` + `string K_S (host key)` + `string Q_S` + `string signature`.
- **RFC 5656**: "point compression MAY be used" — both compressed and uncompressed EC points are legal. (So FINDINGS.md ISSUE-2 "OpenSSH disconnects with compressed points" is RFC-contradicting; must be re-verified empirically — the earlier disconnect may have had a different cause.)
- **RFC 8731** (stored text): "Public keys are defined as strings of 32 bytes for Curve25519"; "Public ephemeral keys are encoded for transmission as standard SSH strings"; message flow identical to RFC 5656 §4. → curve25519 `KEX_ECDH_INIT` = `[type:1][Q_C_len:4=32][Q_C:32]` = **37 bytes total**. (Matches FINDINGS.md ISSUE-3 conclusion; working-tree kex_algo variant is wrong.)
- **RFC 4253 §6** (stored text): padding only needs total packet length multiple of cipher block size or 8 — **no fixed packet sizes anywhere**.
- **FROZEN (negative)**: no 383/384-byte KEXINIT padding; no kex_algo field in KEX_ECDH_INIT; no nested [pub_len] inside Q_C.

## 🧊 FREEZE-F4 (VERIFIED 2026-12-01): exchange hash H + KDF K-encoding

**FROZEN formula** (byte-verified against a live OpenSSH 8.9p1 signature, 2026-12-01):

```
H   = HASH( string(V_C) || string(V_S)
          || string(I_C) || string(I_S)
          || string(K_S) || string(Q_C) || string(Q_S)
          || mpint(K) )

KDF: K1 = HASH( mpint(K) || H || id || session_id ), id = 'A'..'F'
     Kn = HASH( mpint(K) || H || K1 || ... || Kn-1 )
```

- `string(X)` = [u32 len][X]. `I_C`/`I_S` = full KEXINIT messages (type byte 0x14 +
  payload, **no packet padding** — OpenSSH strips padlen/type/padding in
  `ssh_packet_read_poll2` before the kex handler sees the message).
- `mpint(K)` = **[4-byte length][big-endian K, 0x00 pad if MSB set]** — the OpenSSH
  shared-secret bignum2 buffer (`sshbuf_put_bignum2_bytes`, sshbuf-getput-basic.c
  V_8_9_P1: `POKE_U32(d, len+prepend)`). OpenSSH passes this SAME buffer to both
  `kex_gen_hash` (kexgen.c `sshbuf_putb(b, shared_secret)`) and `derive_key`
  (kex.c `ssh_digest_update_buffer(hashctx, shared_secret)`).
- **NO leading K** — RFC 4253 §8 and RFC 5656 both define H without a leading K;
  OpenSSH's kex_gen_hash (identical in V_8_7_P1/V_8_9_P1/master) has none.
- OpenSSH is **RFC-compliant** here (mpint K per RFC 5656: "mpint K, shared secret").
- Hash = the KEX hash algorithm (SHA-256 for ecdh-sha2-nistp256, SHA-512 for
  curve25519/dh-group16, etc.).

**Evidence**:
1. Source: `kex_gen_hash` (kexgen.c) + `sshbuf_put_bignum2_bytes` +
   `ssh_packet_read_poll2` padding strip + `kex_input_kexinit`
   (`sshpkt_ptr`/`sshpkt_get_end` ⇒ kex->peer/my = type-byte payload, no padlen,
   no padding) — all fetched from openssh-portable V_8_9_P1.
2. Empirical (decisive): run4 capture (lego client ↔ docker OpenSSH 8.9p1,
   `/tmp/ssh-capture.log` + `/tmp/lego-ssh-run4.log`). 8 formula variants brute-forced
   against the server's captured ssh-ed25519 signature over KEX_ECDH_REPLY;
   **only** `string×7 + mpint K` verifies. H = `b0576d437b6f8babb98734c66526f5608437d6f79d46ba0a7ce26b4299636b8c`.
3. Production-code check: `EcdhSha2Nistp256.computeExchangeHash` (post-fix)
   reproduces that H exactly on the run4 inputs (Freeze4Verify, Part 1 PASSED).

**Wrong variants (do NOT re-introduce)**:
- Leading `K` (raw or mpint) before V_C — not in RFC, not in OpenSSH.
- Trailing K as raw bytes (no u32 prefix) — OpenSSH's buffer HAS the prefix.
- Trailing K string-framed twice, or mpint **without** MSB 0x00 pad.
- KEXINIT inputs including packet padding, or missing the type byte.
- KDF `HASH(K||H||id||K||count)` (RFC 4253 §7 legacy form) — OpenSSH uses the
  session-id form with bignum2 K.

**Changed files**: all 6 `KexAlgorithm` impls (`computeExchangeHash`),
`BigIntegerUtils.toMpintBytes` (new, bignum2 encoder), `EcdhSha2Nistp256.computeSharedSecret`
(minimal big-endian K, consistent with the other 5 classes), `SshTransportCodec.deriveKey`
(javadoc FROZEN; mpint K restored), `KexAlgorithm` javadoc.

## 🧊 FREEZE-F5 (VERIFIED 2026-12-01): packet padding alignment differs for AEAD

**FROZEN rule** (SshTransportCodec.encode padding):

```
non-AEAD (CTR/CBC/none):  (4 + packet_length) % max(8, blockSize) == 0   // RFC 4253 §6
AEAD        (aes*-gcm):   packet_length % max(8, blockSize) == 0         // OpenSSH-specific
```

- For **aes128-gcm@openssh.com / aes256-gcm@openssh.com** (block size 16),
  `packet_length` (the u32 pktLen field, i.e. [padlen][payload][padding]) must be a
  **multiple of 16**. padlen ≥ 4 still applies.
- ChaCha20-Poly1305 (block size 8 in OpenSSH's table) → multiple of 8; using 16 is
  still valid (superset).

**Why**: OpenSSH 8.9p1 `packet.c` `ssh_packet_read_poll2` (V_8_9_P1, lines ~1560-1576):

```c
if (aadlen) {
    need = state->packlen;                    // AEAD: only payload encrypted
} else {
    need = 4 + state->packlen - block_size;   // non-AEAD: RFC 4253 §6 form
}
if (need % block_size != 0) {
    logit("padding error: need %d block %d mod %d", ...);   // -> DISCONNECT
    return ssh_packet_start_discard(...);
}
```

So for GCM the server requires `packlen % 16 == 0`. A packet with the RFC `(4+plen)`
alignment (e.g. plen=28) passes the RFC check (32 % 16 == 0) but is REJECTED by
OpenSSH with `SSH2_MSG_DISCONNECT "Packet corrupt"` + "message authentication code
incorrect". This is a deliberate OpenSSH tightening for AEAD ciphers, not an RFC rule.

**Evidence**:
1. Source: packet.c V_8_9_P1 (fetched, `ossh_packet_89.c`).
2. Empirical: lego run11 against `sshd -D LogLevel=DEBUG3` (2nd docker container,
   port 2225) — server log shows exactly:
   `padding error: need 28 block 16 mod 12` → `sshpkt_disconnect: sending
   SSH2_MSG_DISCONNECT: Packet corrupt`. 10.3 client C2S GCM packets in the same
   capture were all multiples of 16 (32/48/128) and were accepted.
3. Post-fix: full `SshOpenSshClientInteropTest` 30/30 PASS against OpenSSH 8.9p1.

**Wrong variants (do NOT re-introduce)**: applying the RFC `(4 + packet_length)`
alignment to AEAD ciphers; padding to a multiple of 8 for aes*-gcm.

**Changed files**: `SshTransportCodec.encode` (padding branch: AEAD →
`1 + cp + padLen` alignment; non-AEAD unchanged).

## 🧊 FREEZE-F6 (VERIFIED 2026-12-01): AES-GCM nonce = derived IV, last 8 bytes are the be64 counter

**FROZEN rule** (BaseAesGcm.makeNonce): nonce = 12-byte KEX-derived IV; for packet
sequence `n`, the **last 8 bytes** are incremented as a big-endian 64-bit counter:
`nonce = IV[0..3] || be64(be64(IV[4..11]) + n)`. First packet (n=0) uses the raw IV.
AAD = the 4-byte plaintext pktLen prefix; tag 16 bytes, appended after ciphertext.

**Why**: OpenSSH 8.9 uses OpenSSL's EVP GCM with
`EVP_CTRL_GCM_SET_IV_FIXED(-1, iv)` (whole 12-byte IV, cipher.c V_8_9_P1) and
`EVP_CTRL_GCM_IV_GEN` per packet. OpenSSL 3.x `getivgen` (ciphercommon_gcm.c):
calls `setiv(ctx->iv)` THEN `ctr64_inc(ctx->iv + ivlen - 8)` — i.e. the packet N
uses the stored IV (initial + N, 8-byte be counter at the tail). The derived IV's
tail is NOT zero, so "IV verbatim for all packets" and "be32 seqnr in last 4
bytes" are both WRONG.

**Evidence**:
1. Source: cipher.c V_8_9_P1 (SET_IV_FIXED/IV_GEN calls) + OpenSSL 3.3
   ciphercommon_gcm.c `getivgen`/`gcm_tls_iv_set_fixed` + gcm128.c
   `CRYPTO_gcm128_setiv`.
2. Empirical: lego C2S packets from a live capture decrypt ONLY with
   `nonce = IV[0..3] || be64(be64(IV[4..11]) + seq)` — both conventions "raw IV
   always" and "be32 seq" fail. lego's `BaseAesGcm.makeNonce` already implements
   the correct form (kept; javadoc now cites this evidence).

## 📋 Phase B follow-up fixes (2026-12-01, verified by the 30/30 interop gate)

1. **UTF-8 string sizing** in `SessionChannel` (`requestExec`, `requestSubsystem`,
   `setEnv`, `sendSignal`): buffers were sized with `String.length()` (UTF-16 units)
   but strings are written as UTF-8 → `BufferOverflowException` for non-ASCII.
2. **Channel data fragmentation** in `SshChannel.sendData`: a single
   CHANNEL_DATA packet for any size → `Packet too large` above 32 KB. Now
   fragments to the PEER's max packet size (from CHANNEL_OPEN_CONFIRMATION, wired
   via `WindowManager.setMaxPacketSize`) and waits on the remote window with a
   ReentrantLock/Condition (signaled by WINDOW_ADJUST) instead of a spin loop.
3. **Idempotent disconnect**: `SshTransport.disconnect` early-returns when closed
   (try-with-resources `close()` re-calling `disconnect()` hit a closed socket).
4. **Interop test quality fixes** (test bugs, not client bugs):
   - `testMultipleCommandsInSequenceWithOpenSSH`: re-ran exec on one session 10× —
     RFC 4254 closes a session channel after its command; no conformant server
     accepts a second exec. Rewritten: fresh session per command (intent kept).
   - `testLargeDataTransferWithOpenSSH`: never sent EOF (server `cat > f` waits on
     stdin forever) and expected one `receiveData` call to return all 102 400 bytes
     (data arrives as chunks). Rewritten: `sendData` + `sendEof` + accumulate
     chunks until the channel EOF signal.

## 🧊 FREEZE-F10 (VERIFIED 2026-12-04): AES-CTR counter semantics (BaseCtr)

**FROZEN rules** (`network/ssh/src/main/java/ssg/legoflow/ssh/cipher/BaseCtr.java`):
1. **Counter placement**: the CTR counter is the **LOW 64 bits** of the 16-byte block (high 8 bytes = fixed prefix). This is OpenSSL's EVP CTR convention (`EVP_aes_128_ctr` → 16-byte IV → `ctr64` in the low half), which is what OpenSSH's standard OpenSSL build uses. (RFC 4253 §6.1 literally describes the HIGH 32 bits; OpenSSH's non-OpenSSL built-in `aesctr` follows that wording, but every mainstream OpenSSL-based interop target — OpenSSH, BouncyCastle/MINA — uses low-64. lego-flow targets the OpenSSL convention.)
2. **Counter continuity**: the counter CONTINUES across all packets until a rekey (`blocksSinceKeySetup`, advanced by `(len+15)/16` per call).
3. **Per-call engine re-init is REQUIRED**: SunJCE's `AES/CTR/NoPadding` engine resets its counter to the IV when `doFinal()` returns. A long-lived `Cipher` driven by repeated `update()/doFinal()` pairs re-encrypts every packet after the first with counter 0. Every `encrypt/decrypt` therefore creates a fresh engine initialized from the advanced counter.
4. **No null output**: `decrypt(empty)` returns an empty array, never null — a 16-byte legacy packet decrypts with an empty "rest" half, and null propagated into the codec as an NPE.

**Evidence**: (a) OpenSSH 8.9p1 aes128-ctr captures: packet N+1 decrypts ONLY with the low-64 continuation; the "counter-0" variant reproduced the exact garbling (e.g. seq=4 packet came out as the counter-0 keystream in a live session); (b) MINA 2.14 `BaseCTRCipher` bytecode confirmed: reads `iv[len-8..len]`, adds `blocksProcessed`, re-inits per call — same convention; (c) `CtrProbe` output matched `openssl enc -aes-128-ctr` stream byte-for-byte (probe == openssl: True).

**Wrong variants (do NOT re-introduce)**: shared long-lived Cipher instance; high-32 counter placement; counter reset on NEWKEYS/rekey; returning null for empty input.

## 🧊 FREEZE-F11 (VERIFIED 2026-12-04): legacy-mode packet sizing probe

**FROZEN rule** (`SshTransportCodec.headerPacketLength`): in legacy (length-encrypted) mode the wire's first 4 bytes are ciphertext. To size the packet, a throwaway probe cipher decrypts the first block — and it MUST be initialized from the live decode cipher's **CURRENT** counter position (`BaseCtr.currentIv()`: base IV + `blocksSinceKeySetup`, low-64), NOT from the base IV.

**Why**: from the second legacy packet on, the peer's CTR counter has already advanced by the blocks it consumed. A base-IV probe decrypts with the counter-0 keystream → garbage `packet_length` → `NegativeArraySizeException` (garbage negative length) / wrong-size read. This path is exercised ONLY in legacy (non-AEAD, non-ETM) mode, which is why it stayed hidden while GCM/ETM/chacha cells passed: in those modes the length field is in the clear.

**Wrong variants (do NOT re-introduce)**: probe from base IV; probe that consumes/advances live cipher state (must be stateless — the live cipher decrypts the same block itself right after).

## 🧊 FREEZE-F12 (VERIFIED 2026-12-04): chacha20-poly1305 seqnr→nonce layout

**FROZEN rule** (`ChaCha20Poly1305.chacha20Block`): the SSH sequence number is the 64-bit nonce. OpenSSH's `chachapoly_crypt` builds it with `POKE_U64(seqbuf, seqnr)` (BIG-endian write) and `chacha_ivsetup` reads it back with two little-endian `GET_U32` — the BE-write + LE-read byte-reverses each 32-bit half: `state[14] = bswap32(seqnr >> 32)`, `state[15] = bswap32(seqnr & 0xFFFFFFFF)` (Java: `Integer.reverseBytes`). Block counters: polyKey=0, header(encPktLen)=0, body=1. Wire frame: `[encPktLen:4][encBody][tag:16]` — the length field is CIPHERTEXT (recovered via `decryptHeaderLength`, stateless).

**Why it is pinned by golden vectors** (`ChaCha20Poly1305GoldenTest`): a round-trip test cannot catch a state-layout mistake because BOTH directions share the same layout — the golden tests pin the exact keystream bytes against CAPTURED OpenSSH 8.9p1 wire bytes.

**Wrong variants (do NOT re-introduce)**: raw seqnr in state[14]/[15] (no bswap32); seqnr in the counter slot; "state[13]=seqnr" layouts from older drafts.

## 🧊 FREEZE-F13 (VERIFIED 2026-12-04): client config wiring + honest advertisement

**FROZEN rules**:
1. `SshClient.connect()` builds the KEXINIT via `KexInit.clientKexInit(kex, hostKeys, ciphers, macs, compressions)` from `SshClientConfig` — never a hardcoded `defaultKexInit()`. (Observed bug: a pinned `aes128-ctr` silently negotiated as `aes128-gcm@openssh.com` because the config was ignored.)
2. The advertised host-key list may contain ONLY algorithms the client can actually VERIFY — `HostKeyAlgorithm.create()` supports ssh-ed25519, rsa-sha2-256, rsa-sha2-512 (NO ECDSA). Defaults: `[ssh-ed25519, rsa-sha2-512, rsa-sha2-256]`. Advertising ECDSA → server picks it → "Unsupported host key algorithm" during KEX (same bug class as the server-side host-key advertisement fix).

## Decisions Log

- **D1** (2026-11-30, extended same day): Reference implementations = **BOTH** OpenSSH (CLI client + sshd server) **and** Apache MINA SSHD (client, already used by `SshOpenSShInteropTest`). A CLI-driven interop harness (scripted `ssh` invocations with expected outputs) is added on top of the existing MINA tests. Validity gate applies to BOTH: OpenSSH↔OpenSSH and MINA↔OpenSSH must pass before lego-flow is substituted on either side.
- **D2** (2026-11-30): This WIP.md (in `doc/plans/claude-fixes/`) supersedes `network/ssh/WIP.md` and the stale state sections of `FINDINGS.md`. `FINDINGS.md` becomes the **freeze registry** (verified fixes only).
- **D3** (2026-11-30): Port 2222 is a single shared resource. Every interop run must: (a) assert port free, (b) use exactly one reference server (local OR docker), (c) kill/release it after. Docker sshd service must be added to `interop-tests/docker-compose.core.yml` (currently missing).

## Gate Results (Phase A)

| Cell | Result | Notes |
|------|--------|-------|
| A2: OpenSSH CLI (10.3p1) ↔ docker OpenSSH (8.9p1) | **10/10 PASS** (2026-11-30) | harness `interop-tests/scripts/ssh-interop.sh`; key auth via /tmp/lego-ssh-interop-key (pubkey in container authorized_keys; `.ssh` dir must be owned by legoflow — gotcha) |
| A3: MINA (`SshOpenSShInteropTest`) ↔ docker OpenSSH | **21/21 PASS** (2026-11-30) | `mvn test -pl interop-tests -DskipInteropTests=false -Dtest=SshOpenSShInteropTest` (needs `lego-flow-ssh` installed in ~/.m2 — it is) |
| A2b/A3b: local 10.3p1 server | deferred | separate session (port discipline) |

## Progress Log (newest first)

- **2026-12-04 (FULL MATRIX GREEN — fix effort complete)**: Final-build interop matrix **48/48 PASS**: OpenSSH 8.9p1 client → lego server (9 cells: chacha20 + aes128/192/256-ctr + aes128/256-gcm × curve25519, chacha20/aes128-ctr × ecdh-p256, aes128-ctr + legacy hmac-sha2-256); lego client → OpenSSH server (13: 6 ciphers × curve25519, 6 × ecdh-p256, aes128-ctr + legacy MAC); lego client → MINA 2.14 server RSA-3072 (9); lego client → lego server 2227 rsa-sha2-512 + 2228 rsa-sha2-256 (9); MINA client → lego server (7: default + 6 pinned ciphers); OpenSSH client → lego 2228 rsa-sha2-256 (1). Fixes this round: (1) `BaseCtr` — CTR low-64 counter continuation + per-call re-init (SunJCE doFinal resets the engine) + no-null-on-empty (FREEZE-F10); (2) legacy sizing probe from the live counter via `BaseCtr.currentIv()` (FREEZE-F11); (3) `SshClient` honored `SshClientConfig` via `KexInit.clientKexInit` (FREEZE-F13); (4) client host-key defaults restricted to verifiable algorithms (no ECDSA — FREEZE-F13); (5) chacha20-poly1305 state layout frozen with golden vectors (FREEZE-F12, fixed earlier this effort). All temporary interop diagnostics removed from `SshTransport`/`SshTransportCodec`/`ChaCha20Poly1305` (NEG-DBG, KDF-DBG/KDF-DBG2, WIRE-DBG, LEGACY-DBG, CHACHA-DBG, DEC-DBG, bytesToHex(2), inBytesRead/readOffsetTracker/sendCount, debugKeyHalves, readPacketWithDebug, isChachaNegotiated, stale "state[14]" comments). `network/ssh/FINDINGS.md` re-baselined as the verified-fix registry with explicit retractions of the cycling-era claims (383-byte KEXINIT padding, "RFC 8701", compressed-point disconnect, GCM be32 nonce). `mvn test -pl network/ssh`: **861 tests, 0F/0E/0S** (incl. SshOpenSshClientInteropTest 30/30 live). Docs: module ARCHITECTURE.md (BaseCtr, client section, probe), module REQUIREMENTS.md, root REQUIREMENTS.md, WIP.md registry.
- **2026-12-02 (cleanup complete, module fully green)**: Removed 18 debug/capture test artifacts left by earlier fix cycles — all were print-only or always-skipped, all opened raw sockets to `127.0.0.1:2222` without exception guards (they would ERROR in CI where no docker sshd exists), several used `Thread.sleep` or invoked `docker` from inside a test. Removed: `SshReversedApproachTest` (shelled out to `sshpass ssh`; raw-socket KEX trace with no assertions), `SshWireCompareTest`, `SshWireComparisonTest`, `SshPostKexCaptureTest`, `SshOpenSshKexCaptureTest`, `SshKexdhInitComparisonTest`, `SshKexdhInitWireCaptureTest`, `SshKexdhInitWireComparisonTest`, `SshOpenSshKexInitCaptureTest`, `SshOpenSshKexDhInitCaptureTest`, `SshOpenSshKexInitComparisonTest`, `SshKexInitCompareTest`, `SshOpenSshServerBytesTest`, `SshRawKexTest`, `SshBasicConnectivityTest` (unreachable assertions after `assumeTrue(false)`), `SshKexInitExactComparisonTest` / `SshKexInitExactByteComparisonTest` (dead placeholders / assertion-free hex dumps), `SshServerPacketDebugTest` (`docker run` inside a test). The wire-format facts these printed are preserved in the FREEZE registry and in `SshOpenSshClientInteropTest`. Final state: **856 tests, 0 failures, 0 errors, 0 skipped** (89 test classes); `SshOpenSshClientInteropTest` **30/30 PASS** in the same run against docker OpenSSH 8.9p1 on 2222. Docs updated: module ARCHITECTURE.md (AEAD padding rule, GCM nonce convention, WindowManager lock/condition), AGENTS.md test counts (430→856 tests, 57→89 files), root REQUIREMENTS.md.
- **2026-12-01 (Phase B GATE PASSED)**: `SshOpenSshClientInteropTest` **30/30 PASS** against docker OpenSSH 8.9p1 (both the plain server on 2222 and a `sshd -D LogLevel=DEBUG3` second container on 2225 used for server-side diagnosis). Root cause of the post-FREEZE-F4 stall (server silent after lego's first C2S packet): **padding alignment** — OpenSSH requires `packet_length % 16 == 0` for AEAD ciphers (packet.c `need = packlen` when aadlen>0), lego used the RFC `(4+plen)` form → `padding error: need 28 block 16 mod 12` → DISCONNECT "Packet corrupt" (see FREEZE-F5). Also froze the GCM nonce construction (FREEZE-F6) after decrypting live captures with the OpenSSL-3 `be64(IV[4..11])+seq` convention. Follow-up fixes: UTF-8 sizing in SessionChannel, channel-data fragmentation to peer max packet size + condition-based window wait, idempotent disconnect; two interop tests rewritten (protocol-impossible exec-on-closed-session; missing EOF + chunked read). Full module suite: 902 tests, remaining failures are 12 stale debug/capture tests from earlier cycles (committed) → cleanup phase. Aes128GcmTest 8/8 after re-aligning two stale message assertions.
- **2026-12-01 (diagnosis tooling)**: Server-side visibility achieved two ways: (a) relay-capture of both sides (`/tmp/ssh_relay.py`, log arg + upstream arg), (b) second docker container `sshd-dd` from the same image with `sshd -D -p 22 -o LogLevel=DEBUG3` — `sshd -d` handles only ONE connection (sshd.c: closes listen socket in debug mode), so multi-connection debug requires `-D` + LogLevel, and child-process logs go to syslog: a tiny python unix-dgram listener on `/dev/log` inside the container captures them (`/tmp/sshd-syslog.log`). Note: OpenSSH 8.9 ECDH_REPLY signature is a NESTED string [string method][string blob] (83 bytes total for ed25519) — lego's ECDH_REPLY parser must unwrap one string level, then method+blob.
- **2026-12-01 (FREEZE-F4 verified)**: Exchange hash H root-caused and frozen (see FREEZE-F4 section). The run4 failure (lego could not decrypt OpenSSH's post-NEWKEYS traffic) was traced to a wrong H: old lego hashed a leading K (raw value-only bytes, no u32) + string×7 + value-only trailing K; OpenSSH hashes string×7 + bignum2(K) with 4-byte length prefix. Fixed in all 6 KEX classes; KDF reverted to bignum2 K (it had been correct, was briefly changed to raw bytes in the same session — reverted). Verified: (1) captured OpenSSH signature verifies over the new H, (2) production `computeExchangeHash` reproduces it. Pending: live `SshOpenSshClientInteropTest` rerun + unit-test re-alignment.
- **2026-11-30 (A3 done)**: MINA ↔ docker OpenSSH 21/21 PASS → **Phase A gate complete** (docker 8.9p1 server). Local 10.3p1 server verification deferred to post-fix (separate session, same harness, key auth for local user). Now Phase B: FREEZE-F1 (KEX_ECDH_INIT format) + lego client vs OpenSSH.
- **2026-11-30 (A2 done)**: docker sshd provisioned (`interop-tests/docker-compose.ssh.yml`, container `sshd-interop`, OpenSSH 8.9p1 Ubuntu, port 2222). CLI harness 10/10 PASS → gate validated for CLI cells.
- **2026-11-30 (investigation)**: Baseline `mvn test -pl network/ssh` (working tree): 866 run, 1 fail, 40 err, 9 skip — errors are live-server-dependent debug/capture tests + SshIntegrationTest (lego↔lego) 21/24 ERROR at clean HEAD: "Only uncompressed EC points are supported" → root cause = client KEX_ECDH_INIT extra `payload_len` field (🔬 REAL BUG #1). "RFC 8701" proven to be a TLS doc — all strict-KEX-padding claims are fabrications. RFC library created in `doc/rfcs/` (9 RFCs + URL index). PLAN.md written. Working-tree SshTransport.java changes stashed (do not restore wholesale).
- **2026-11-30**: Created this file per task. Environment verified (local OpenSSH 10.3p1, docker up, port 2222 free). Inventoried working tree: SshTransport.java mid-debug w/ non-RFC KEX_ECDH_INIT format; 3 conflicting tracking docs identified.
- (earlier history: see git log + old `network/ssh/WIP.md` — do not treat as current)
