# SSH Implementation Compatibility Matrix

> **Date:** 2026-11-08  
> **Module:** network/ssh  
> **Status:** Partial — ChaCha20-Poly1305 interop blocked

---

## 1. Reference Implementations Overview

| Implementation | Language | License | First Release | Latest | Client | Server | ChaCha20-Poly1305 |
|---------------|----------|---------|---------------|--------|--------|--------|-------------------|
| **OpenSSH** | C | BSD | 1999 | 10.6 | ✅ | ✅ | ✅ Native |
| **Apache MINA SSHD** | Java | Apache-2.0 | 2009 | 2.20.1 | ✅ | ✅ | ✅ Since 2.9.0 |
| **libssh** | C | LGPL-2.1 | 2003 | 0.12.2 | ✅ | ✅ | ✅ |
| **libssh2** | C | BSD | 2004 | 1.11.1 | ✅ | ❌ | ❌ Not implemented |
| **JSch** | Java | BSD | 2002 | 0.2.17 | ✅ | ✅ | ❌ Not implemented |
| **AsyncSSH** | Python | EPL-2.0 | 2013 | 2.24.1 | ✅ | ✅ | ✅ |
| **Paramiko** | Python | LGPL-2.1 | 2003 | 3.5.0 | ✅ | ✅ | ❌ Not implemented |
| **Russh** | Rust | Apache-2.0 | 2022 | 0.65.1 | ✅ | ✅ | ✅ |
| **wolfSSH** | C | Dual | 2016 | 1.6.0 | ✅ | ✅ | ✅ |
| **Dropbear** | C | MIT | 2003 | 2026.94 | ✅ | ✅ | ❌ Not implemented |

**Key Finding:** libssh2 (widely deployed in embedded systems) does NOT support ChaCha20-Poly1305@openssh.com, creating a compatibility gap for clients that only offer this cipher.

---

## 2. Cipher Compatibility Matrix

| Cipher | OpenSSH | MINA SSHD | libssh | libssh2 | JSch | AsyncSSH | Paramiko | Russh | Lego-Flow |
|--------|---------|-----------|--------|---------|------|----------|----------|-------|-----------|
| **aes128-ctr** | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **aes192-ctr** | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **aes256-ctr** | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **aes128-gcm@openssh.com** | ✅ | ✅ | ✅ | ❌ | ❌ | ✅ | ❌ | ✅ | ✅ |
| **aes256-gcm@openssh.com** | ✅ | ✅ | ✅ | ❌ | ❌ | ✅ | ❌ | ✅ | ✅ |
| **chacha20-poly1305@openssh.com** | ✅ | ✅ | ✅ | ❌ | ❌ | ✅ | ❌ | ✅ | ⚠️ Interop fails |
| **3des-cbc** | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ❌ |
| **blowfish-cbc** | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ❌ |

**Legend:** ✅ Supported | ❌ Not supported | ⚠️ Partial/Problematic

---

## 3. Key Exchange Compatibility Matrix

| KEX Algorithm | RFC | OpenSSH | MINA SSHD | libssh | libssh2 | JSch | AsyncSSH | Paramiko | Russh | Lego-Flow |
|---------------|-----|---------|-----------|--------|---------|------|----------|----------|-------|-----------|
| **diffie-hellman-group14-sha256** | RFC 8268 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **diffie-hellman-group16-sha512** | RFC 8268 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **diffie-hellman-group14-sha1** | RFC 4253 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |
| **diffie-hellman-group1-sha1** | RFC 4253 | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |
| **ecdh-sha2-nistp256** | RFC 5656 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **ecdh-sha2-nistp384** | RFC 5656 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **ecdh-sha2-nistp521** | RFC 5656 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **curve25519-sha256** | RFC 8731 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **curve25519-sha256@libssh.org** | libssh | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ | ✅ | ✅ | ❌ |
| **kex-strict-c-v00@openssh.com** | OpenSSH | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **kex-strict-s-v00@openssh.com** | OpenSSH | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |

---

## 4. MAC Compatibility Matrix

| MAC Algorithm | RFC | OpenSSH | MINA SSHD | libssh | libssh2 | JSch | AsyncSSH | Paramiko | Russh | Lego-Flow |
|---------------|-----|---------|-----------|--------|---------|------|----------|----------|-------|-----------|
| **hmac-sha2-256** | RFC 4253 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **hmac-sha2-512** | RFC 4253 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **hmac-sha2-256-etm@openssh.com** | OpenSSH | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **hmac-sha2-512-etm@openssh.com** | OpenSSH | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **hmac-sha1** | RFC 4253 | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |
| **hmac-sha1-96** | RFC 4253 | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ❌ |

---

## 5. Host Key Algorithm Compatibility

| Host Key Algorithm | RFC | OpenSSH | MINA SSHD | libssh | libssh2 | JSch | AsyncSSH | Paramiko | Russh | Lego-Flow |
|--------------------|-----|---------|-----------|--------|---------|------|----------|----------|-------|-----------|
| **ssh-ed25519** | RFC 8701 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **ecdsa-sha2-nistp256** | RFC 5656 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **ecdsa-sha2-nistp384** | RFC 5656 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **rsa-sha2-256** | RFC 8332 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **rsa-sha2-512** | RFC 8332 | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| **ssh-rsa** | RFC 4253 | ✅ (deprecated) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |

---

## 6. ChaCha20-Poly1305 Implementation Details

### 6.1 Key Derivation

| Implementation | K_1 (header) | K_2 (payload) | Poly1305 key |
|---------------|--------------|---------------|--------------|
| **OpenSSH** | Second 32 bytes | First 32 bytes | ChaCha20(K_2, seq=IV, counter=0) |
| **MINA SSHD** | Second 32 bytes | First 32 bytes | ChaCha20(K_2, seq=IV, counter=0) |
| **libssh** | Second 32 bytes | First 32 bytes | ChaCha20(K_2, seq=IV, counter=0) |
| **Lego-Flow** | ❓ | ❓ | ChaCha20(K_2, seq=IV, counter=0) |

**Note:** The IETF draft `draft-ietf-sshm-chacha20-poly1305-04` specifies:
- K_1 = second half (for packet length encryption)
- K_2 = first half (for payload encryption + Poly1305)

### 6.2 Nonce Construction

| Implementation | Nonce Layout | Counter Layout |
|---------------|--------------|----------------|
| **OpenSSH** | 8-byte IV XOR (seq as LE words) | 64-bit: low 32=counter, high 32=0 |
| **MINA SSHD** | 8-byte IV XOR (seq as LE words) | 64-bit: low 32=counter, high 32=0 |
| **libssh** | 8-byte IV XOR (seq as LE words) | 64-bit: low 32=counter, high 32=0 |
| **Lego-Flow** | 8-byte IV XOR (seq as LE words) | 64-bit: low 32=counter, high 32=0 |

### 6.3 Counter Assignment

| Implementation | Packet Length | Payload |
|---------------|---------------|---------|
| **OpenSSH** | counter=0 | counter=1 |
| **MINA SSHD** | counter=0 | counter=1 |
| **libssh** | counter=0 | counter=1 |
| **Lego-Flow** | counter=0 | counter=1 |

### 6.4 Poly1305 Tag Computation

| Implementation | Tag Input | AAD |
|---------------|-----------|-----|
| **OpenSSH** | poly1305(key, enc_payload) | None |
| **MINA SSHD** | poly1305(key, enc_payload) | None |
| **libssh** | poly1305(key, enc_payload) | None |
| **Lego-Flow** | poly1305(key, enc_payload) | None |

**Current Status:** All implementations agree on the algorithm, but Lego-Flow's tag computation produces different results than MINA/OpenSSH. Root cause: **unknown** — requires packet capture analysis.

---

## 7. Protocol Extensions and Variants

### 7.1 OpenSSH-Specific Extensions

| Extension | Description | OpenSSH | MINA SSHD | libssh | Lego-Flow |
|-----------|-------------|---------|-----------|--------|-----------|
| **kex-strict-c-v00@openssh.com** | Client strict KEX extension | ✅ | ✅ | ✅ | ✅ |
| **kex-strict-s-v00@openssh.com** | Server strict KEX extension | ✅ | ✅ | ✅ | ✅ |
| **ext-info-c** | Extended key exchange info | ✅ | ✅ | ✅ | ❌ |
| **ext-info-s** | Extended key exchange info | ✅ | ✅ | ✅ | ❌ |
| **server-sig-algs** | Server signature algorithms | ✅ | ✅ | ✅ | ❌ |
| **publickey-hostbound@openssh.com** | Host-bound public keys | ✅ | ✅ | ❌ | ❌ |
| **publickey-hostbound-v00@openssh.com** | Host-bound public keys v0 | ✅ | ✅ | ❌ | ❌ |

### 7.2 libssh-Specific Extensions

| Extension | Description | libssh | OpenSSH | MINA SSHD | Lego-Flow |
|-----------|-------------|--------|---------|-----------|-----------|
| **curve25519-sha256@libssh.org** | Alternative Curve25519 KEX | ✅ | ✅ | ✅ | ❌ |

### 7.3 Compression Variants

| Compression | RFC | OpenSSH | MINA SSHD | libssh | JSch | Lego-Flow |
|-------------|-----|---------|-----------|--------|------|-----------|
| **none** | RFC 4253 | ✅ | ✅ | ✅ | ✅ | ✅ |
| **zlib** | RFC 4253 | ✅ | ✅ | ✅ | ✅ | ✅ |
| **zlib@openssh.com** | OpenSSH | ✅ | ✅ | ✅ | ❌ | ✅ |

**Key Difference:** zlib@openssh.com uses "delayed" compression (negotiated after KEX), while zlib is available immediately.

---

## 8. Legoflow SSH Server Specifics

### 8.1 Current Implementation Choices

| Aspect | Legoflow Choice | Rationale |
|--------|-----------------|-----------|
| **ChaCha20-Poly1305** | Implemented but interop blocked | RFC 8439 vectors pass; wire-level interop fails |
| **AES-GCM** | RFC 5647 compliant | Nonce = IV per RFC 5647 |
| **Strict KEX** | Supported | kex-strict-c-v00/s-v00 extensions |
| **Extended KEX** | ❌ Not implemented | ext-info-c/s not needed for basic interop |
| **Host-bound keys** | ❌ Not implemented | OpenSSH-specific extension |
| **Certificate support** | ✅ Implemented | OpenSSH certificate format |
| **Agent forwarding** | ✅ Implemented | SSH agent protocol |
| **SFTP v3** | ✅ Implemented | With OpenSSH extensions |
| **SCP** | ✅ Implemented | Both client and server |

### 8.2 Algorithm Priority Order

```
Client preference (default):
  1. chacha20-poly1305@openssh.com
  2. aes256-gcm@openssh.com
  3. aes128-gcm@openssh.com
  4. aes256-ctr
  5. aes192-ctr
  6. aes128-ctr

Server preference (default):
  1. chacha20-poly1305@openssh.com
  2. aes256-gcm@openssh.com
  3. aes128-gcm@openssh.com
  4. aes256-ctr
  5. aes192-ctr
  6. aes128-ctr
```

### 8.3 Known Deviations from Reference Implementations

| Aspect | Legoflow | OpenSSH/MINA | Impact |
|--------|----------|--------------|--------|
| **ChaCha20 nonce** | IV XOR seq (LE) | Same | None (should be compatible) |
| **Poly1305 key** | Dynamic via ChaCha20 | Same | None (should be compatible) |
| **Tag computation** | poly1305(key, payload) | Same | **BLOCKED** — tag mismatch |
| **Version string** | `SSH-2.0-LegoFlow_1.0` | `SSH-2.0-OpenSSH_9.6` | May affect some servers |
| **KEXINIT padding** | Padded for strict KEX | Same | Compatible |

---

## 9. Interop Test Coverage

### 9.1 Current Test Matrix

| Test | Local Server | MINA Server | OpenSSH Server | libssh Server |
|------|--------------|-------------|----------------|---------------|
| Version exchange | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |
| Password auth | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |
| Public key auth | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |
| Session/exec | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |
| SFTP | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |
| SCP | ✅ | ❌ Blocked | ❌ Not available | ❌ Not available |

### 9.2 Recommended Test Expansion

| Reference | Status | Effort | Priority |
|-----------|--------|--------|----------|
| **MINA SSHD** | Blocked (ChaCha20) | Fix interop | High |
| **OpenSSH container** | Not available | Add testcontainer | High |
| **libssh server** | Not available | Add testcontainer | Medium |
| **JSch client** | Not available | Add client interop | Medium |
| **AsyncSSH client** | Not available | Python test script | Low |

---

## 10. Recommendations

### 10.1 Immediate Actions

1. **Fix ChaCha20-Poly1305 interop** — Capture wire bytes from MINA server, compare with our implementation
2. **Add OpenSSH testcontainer** — Use `openssh-server` image for real-world testing
3. **Document known limitations** — Update README with compatibility matrix

### 10.2 Short-term Actions

4. **Add libssh interop test** — Use testcontainer with libssh-based server
5. **Add JSch client test** — Verify our server works with Java ecosystem
6. **Implement ext-info-c/s** — Required for some OpenSSH versions

### 10.3 Long-term Actions

7. **Add curve25519-sha256@libssh.org** — For libssh compatibility
8. **Add host-bound key support** — For OpenSSH 9.0+ compatibility
9. **Add server-sig-algs** — For modern OpenSSH compatibility

---

## 11. References

- [RFC 4251-4256](https://datatracker.ietf.org/doc/html/rfc4251) — SSH-2 Protocol Framework
- [RFC 5647](https://datatracker.ietf.org/doc/html/rfc5647) — AES-GCM for SSH
- [RFC 8268](https://datatracker.ietf.org/doc/html/rfc8268) — DH Group Exchange
- [RFC 8731](https://datatracker.ietf.org/doc/html/rfc8731) — Curve25519 for SSH
- [RFC 8439](https://datatracker.ietf.org/doc/html/rfc8439) — ChaCha20-Poly1305
- [OpenSSH PROTOCOL.chacha20poly1305](https://github.com/openssh/openssh-portable/blob/master/PROTOCOL.chacha20poly1305)
- [IETF Draft](https://datatracker.ietf.org/doc/html/draft-ietf-sshm-chacha20-poly1305-04)
- [SSH Comparison](https://ssh-comparison.quendi.de/)
- [MINA SSHD](https://mina.apache.org/sshd-project/)
- [libssh](https://libssh.org/)

---

*Document generated: 2026-11-08*
