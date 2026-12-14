# SSH Module — Verified Fixes (Freeze Registry)

> **STRICT RULE**: Do NOT re-evaluate the fixes documented here. Each entry was
> verified against a reference implementation (OpenSSH 8.9p1 and/or Apache MINA
> sshd 2.14.0) with source-level and/or wire-level evidence, and re-verified by
> the full interop matrix (2026-12-04). If a proposed change conflicts with an
> entry, REVERT the proposed change and record the conflict in
> `doc/plans/claude-fixes/WIP.md` first.
>
> **Superseded**: the 2026-11-28 version of this file (issue list
> "ISSUE-1..3") documented UNVERIFIED claims from the fix/revert cycling
> period. Those claims are retracted below. It is replaced by this registry;
> the detailed evidence for each freeze lives in
> `doc/plans/claude-fixes/WIP.md` (sections FREEZE-F*) and in the frozen
> javadoc of the affected classes.

## Verified Fixes

| # | Fix | Class/files | Evidence |
|---|-----|-------------|----------|
| F1 | `KEX_ECDH_INIT` (30) = `byte type + string Q_C` ONLY — no kex_algo field, no nested length prefix, no reserved field | `SshTransport.buildKexInitMessage` | RFC 5656 §3.1 / RFC 8731 stored text; OpenSSH accepts exactly this |
| F4 | Exchange hash H = `HASH(string(V_C)‖string(V_S)‖string(I_C)‖string(I_S)‖string(K_S)‖string(Q_C)‖string(Q_S)‖mpint(K))`; KDF uses bignum2 K (4-byte length prefix); no leading K; I_C/I_S = KEXINIT payloads WITHOUT packet padding | all 6 `KexAlgorithm` impls, `SshTransportCodec.deriveKey` | Byte-verified against a live OpenSSH 8.9p1 signature (8 formula variants brute-forced, only this verifies) |
| F5 | Padding: non-AEAD `(4+packet_length) % max(8,blockSize) == 0`; **AEAD (GCM): `packet_length % 16 == 0`** (OpenSSH `packet.c`: `need = packlen` when AAD present) | `SshTransportCodec.encode` | OpenSSH 8.9 DISCONNECT "Packet corrupt" on `(4+plen)`-aligned GCM packets; all 48 matrix cells green post-fix |
| F6 | AES-GCM nonce = 12-byte KEX-derived IV, last 8 bytes = be64 counter incremented per packet: `IV[0..3] ‖ be64(be64(IV[4..11]) + n)`; AAD = 4-byte clear pktLen; tag 16 | `BaseAesGcm` | OpenSSL 3.x `getivgen` (ciphercommon_gcm.c) + live-capture decrypt |
| F7 | Negotiation MUST follow client preference order (RFC 4253 §7.1: "first algorithm on the CLIENT's name-list that is also on the server's" wins) | `SshTransport.negotiate` | Server/client picking different algorithms whenever preference orders disagreed (observed vs MINA) |
| F8 | After USERAUTH_SUCCESS the server MUST accept connection-layer packets (CHANNEL_OPEN, 90) immediately — OpenSSH does NOT send an ssh-connection service request | `SshServer` | Verified on OpenSSH 8.9p1 server + 10.3 client |
| F9 | DH and ECDH KEX both use message numbers 30 (INIT) / 31 (REPLY) even under strict KEX; 33/34 accepted on input, never sent | `SshTransport` constants | Verified against OpenSSH 8.9p1 + 10.3 with strict KEX negotiated |
| F10 | AES-CTR: counter = **low 64 bits** of the 16-byte block, CONTINUES across packets until rekey, and every encrypt/decrypt must (re-)initialize the JCE engine from the advanced counter — SunJCE `doFinal()` resets the engine counter to the IV | `BaseCtr` | OpenSSH 8.9p1 aes128-ctr captures decrypt only with low-64 continuation; MINA `BaseCTRCipher` bytecode reads `iv[len-8..len]` + `blocksProcessed`; round 2-onward counter-0 garbling reproduced and fixed |
| F11 | Legacy (length-encrypted) packet sizing: the probe cipher MUST be initialized from the live decode cipher's CURRENT counter (`BaseCtr.currentIv()`), not the base IV; CTR `decrypt(empty)` must return an empty array, never null | `SshTransportCodec.headerPacketLength`, `BaseCtr` | Counter-0 probe garbled every legacy packet after the first (NegativeArraySizeException / NPE); all legacy MAC cells green in both directions post-fix |
| F12 | chacha20-poly1305: seqnr is the ChaCha nonce — OpenSSH writes it `POKE_U64` (big-endian) and `chacha_ivsetup` reads it back as two little-endian `GET_U32`, so state[14] = bswap32(seqnr>>32), state[15] = bswap32(seqnr); counters polyKey=0, header=0, body=1; length field is CIPHERTEXT; tag over [encLen‖encBody] | `ChaCha20Poly1305` | Pinned by `ChaCha20Poly1305GoldenTest` against captured OpenSSH 8.9p1 wire bytes; round-trip tests alone cannot catch this (both directions share the layout) |
| F13 | Client KEXINIT MUST be built from `SshClientConfig` (`KexInit.clientKexInit`), never a hardcoded default; the advertised host-key list may contain ONLY algorithms `HostKeyAlgorithm.create()` can verify (ssh-ed25519, rsa-sha2-256, rsa-sha2-512 — NO ECDSA) | `SshClient`, `KexInit`, `SshClientConfig` | Pinned cipher silently negotiated as aes128-gcm (config ignored); ECDSA advertisement → "Unsupported host key algorithm" |

## Retractions (2026-11-28 file — do NOT re-apply)

| Old claim | Reality |
|-----------|---------|
| "RFC 8701" strict-KEX rules (383-byte KEXINIT payload, fixed post-NEWKEYS packet sizes) | **Fabricated.** RFC 8701 is "Applying GREASE to TLS Extensibility" (a TLS document). Strict KEX is a non-standard OpenSSH extension; its actual behavior: KEXINIT uses NORMAL padding, only KEXDH_INIT/REPLY get strict padding, and even then OpenSSH still uses message numbers 30/31 (F9) |
| "KEXINIT MUST use strict 383-byte padding" (ISSUE-1) | KEXINIT uses normal padding (verified: OpenSSH 8.9p1 accepts lego's normal-padded KEXINIT; strict KEX negotiated in the same sessions) |
| "OpenSSH disconnects with compressed EC points" (ISSUE-2) | RFC 5656 allows both forms; the earlier disconnect had a different cause (see F1 — the malformed KEX_ECDH_INIT) |
| "AES-GCM nonce = 12-byte fixed nonce \|\| 4-byte counter" | Wrong convention — the derived IV's tail is NOT zero; the counter is the trailing 8 be64 bytes incremented per packet (F6) |
| Test-status table referencing `SshKexdhInitCaptureTest`, `SshReversedApproachTest`, `SshKexInitComparisonTest`, `docker-compose.core.yml sshd` | Those debug test classes were removed (2026-12-02); the interop harness lives in `interop-tests/scripts/ssh-interop.sh` + `network/ssh/src/test/.../SshOpenSshClientInteropTest` (assumption-gated on a live sshd at `interop.sshd.port`, default 2222) |

## Current Verification State (2026-12-04)

- **Interop matrix (48/48 PASS)**: OpenSSH 8.9p1 client → lego server; lego client → OpenSSH 8.9p1 server; lego client → MINA sshd 2.14.0 server; lego client → lego server; MINA client → lego server; across chacha20-poly1305, aes128/192/256-ctr, aes128/256-gcm, ETM and legacy (hmac-sha2-256) MACs, curve25519 + ecdh-sha2-nistp256 KEX, rsa-sha2-512 and rsa-sha2-256 host keys.
- **Unit tests**: `mvn test -pl network/ssh` → 861 tests, 0 failures, 0 errors, 0 skipped (includes `SshOpenSshClientInteropTest` 30/30 against the live OpenSSH 8.9p1 container when it is up, skipped otherwise).

## Build / Test Commands

```bash
# Unit tests (no external deps; live-OpenSSH tests self-skip when no sshd on 2222)
mvn test -pl network/ssh

# Interop harness (needs an OpenSSH server on the given port, pubkey auth)
interop-tests/scripts/ssh-interop.sh 127.0.0.1 2222 legoflow /tmp/lego-ssh-interop-key
```
