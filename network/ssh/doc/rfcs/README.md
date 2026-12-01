# SSH Module — RFC Library

Authoritative protocol texts stored in git for compliance verification and internal doc references.
**Always verify protocol claims against these files (or the source URL) — not against memory or prior "findings".**

> ⚠️ **Do not cite "RFC 8701" for SSH.** RFC 8701 is a TLS GREASE document. Strict KEX
> (`kex-strict-c/s-v00@openssh.com`) is a **non-standard OpenSSH extension** — see
> [../plans/claude-fixes/WIP.md](../plans/claude-fixes/WIP.md), Critical Finding section.

## Stored RFCs

| File | Title | Relevance to this module | Source URL |
|------|-------|--------------------------|------------|
| [rfc4253.txt](rfc4253.txt) | The SSH Transport Layer Protocol | Packet format (§6), key exchange (§8), key derivation (§7.2), NEWKEYS (§11) — **primary** | https://www.rfc-editor.org/rfc/rfc4253.txt |
| [rfc4252.txt](rfc4252.txt) | The SSH Authentication Protocol | userauth message flow (§5), password/pubkey/keyboard-interactive | https://www.rfc-editor.org/rfc/rfc4252.txt |
| [rfc4254.txt](rfc4254.txt) | The SSH Connection Protocol | channels, session, exec, global requests (§5) | https://www.rfc-editor.org/rfc/rfc4254.txt |
| [rfc5656.txt](rfc5656.txt) | Elliptic Curve Diffie-Hellman (ECDH) Key Exchange | KEX_ECDH_INIT/REPLY format (§3), Q_C/Q_S encoding | https://www.rfc-editor.org/rfc/rfc5656.txt |
| [rfc8731.txt](rfc8731.txt) | The curve25519-sha256 Key Exchange | curve25519 KEX specifics; K_C = 32-byte raw x25519 key | https://www.rfc-editor.org/rfc/rfc8731.txt |
| [rfc4419.txt](rfc4419.txt) | Diffie-Hellman Group Exchange | group-exchange KEX (not currently implemented) | https://www.rfc-editor.org/rfc/rfc4419.txt |
| [rfc7748.txt](rfc7748.txt) | X25519 Function | x25519 math used by curve25519-sha256 KEX | https://www.rfc-editor.org/rfc/rfc7748.txt |
| [rfc5647.txt](rfc5647.txt) | Galois/Counter Mode (GCM) | AES-128/256-GCM cipher (nonce layout, tag) | https://www.rfc-editor.org/rfc/rfc5647.txt |
| [rfc8439.txt](rfc8439.txt) | ChaCha20 and Poly1305 | chacha20-poly1305@openssh.com cipher primitives | https://www.rfc-editor.org/rfc/rfc8439.txt |

## OpenSSH-specific (NON-RFC) documents

These are OpenSSH extensions with no RFC. Authoritative sources are the OpenSSH release notes /
PROTOCOL.* files in the OpenSSH tree. For `kex-strict-*-v00@openssh.com`, treat the **captured
OpenSSH wire behavior** (see interop captures) as ground truth.

| Extension | Source |
|-----------|--------|
| `kex-strict-c/s-v00@openssh.com` | OpenSSH 8.9 release notes: https://www.mirror.koddler.net/openssh/CHANGES (or https://www.openssh.com/); behavior captured empirically |
| `chacha20-poly1305@openssh.com` | OpenSSH PROTOCOL.chacha20poly1305 (https://github.com/openssh/openssh-portable/blob/master/PROTOCOL.chacha20poly1305) |
| `ssh-ed25519` host key | OpenSSH PROTOCOL.ed25519 (https://github.com/openssh/openssh-portable/blob/master/PROTOCOL.ed25519) |
| `aes*-gcm@openssh.com` | OpenSSH source (cipher.c, kex.c) |

## Key sections for the KEX fix work

- RFC 4253 §6 — binary packet protocol (padding: "the overall length of the packet MUST be a multiple of the cipher block size or 8, whichever is larger" — no fixed sizes)
- RFC 4253 §8 — Diffie-Hellman key exchange (message formats 30-34, exchange hash H)
- RFC 4253 §7.2 — key derivation (`HASH(K || H || <char> || <session_id>)`)
- RFC 4253 §11 — changing keys (NEWKEYS 21)
- RFC 5656 §3 — ECDH messages (INIT: `byte + string Q_C` only)
- RFC 8731 §3 — curve25519: "the client's public value K_C is ... a 32-octet string"
