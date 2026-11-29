# SSH Module — Findings, Fixes & Reverts

> **STRICT RULE**: Do NOT re-evaluate issues documented here. Apply the fix once and move on.
> If you encounter a symptom that matches a documented issue, apply the documented fix immediately.
> If a proposed fix conflicts with a documented fix, REVERT the proposed change.

---

## Current State (2026-11-28)

### All Fixes Applied

| Issue | Fix | Status |
|-------|-----|--------|
| KEXINIT strict KEX padding | 383 bytes payload (packet_length=384) | ✅ COMMITTED |
| EC point format (EcdhSha2Nistp256) | Uncompressed 65-byte format (0x04 || 32-byte X || 32-byte Y) | ✅ COMMITTED |
| KEXDH_INIT reserved field | Removed (per RFC 5656/7748) | ✅ COMMITTED |
| readPacketSkipIgnore() | Added to skip SSH_MSG_IGNORE (type 10) during KEX | ✅ COMMITTED |
| ext-info-c in KexInit | Included for OpenSSH 8.9p1+ compatibility | ✅ COMMITTED |
| AES-GCM nonce construction | 12-byte fixed nonce || 4-byte counter | ✅ COMMITTED |
| MAC key derivation | Algorithm-specific key lengths (32 for sha256, 64 for sha512) | ✅ COMMITTED |

---

## ISSUE-1: KEXINIT Padding Size (CRITICAL)

**Commit:** f2720b92
**File:** `network/ssh/src/main/java/ssg/legoflow/ssh/kex/KexInit.java`
**Line:** 79-81

### Problem
RFC 8701 strict KEX requires KEXINIT (type 20) to have packet_length=384 (payload=383 bytes including padding_length byte).

### Fix
```java
// Pad to 383 bytes for strict KEX (kex-strict-c-v00@openssh.com)
// Per RFC 8701, KEXINIT (type 20) must have packet_length=384 (payload=383)
if (padToStrictKex && result.length < 383) {
    byte[] padded = Arrays.copyOf(result, 383);
    new SecureRandom().nextBytes(Arrays.copyOfRange(padded, result.length, 383));
    result = padded;
}
```

### WARNING
Do NOT change to 380 bytes or any other value. 380 was an incorrect interpretation. The correct value is **383 bytes payload** (packet_length=384 total).

---

## ISSUE-2: EC Point Format (CRITICAL)

**Commit:** f2720b92 (restored from bef14ec9)
**File:** `network/ssh/src/main/java/ssg/legoflow/ssh/kex/EcdhSha2Nistp256.java`
**Line:** 44-45

### Problem
OpenSSH 8.9p1 expects uncompressed EC point format (0x04 || 32-byte X || 32-byte Y = 65 bytes). Compressed format causes server disconnect.

### Fix
```java
@Override
public byte[] localPublicValue() {
    ECPublicKey pub = (ECPublicKey) keyPair.getPublic();
    return encodeEcPoint(pub.getW(), 32);
}
```

Where `encodeEcPoint` produces uncompressed format with 0x04 prefix.

### History
- Original: uncompressed ✅
- Temporary fix to compressed: WRONG ❌
- Restored uncompressed: CORRECT ✅

### WARNING
Do NOT change to compressed format (0x02/0x03 prefix). OpenSSH 8.9p1 disconnects with compressed EC points.

---

## ISSUE-3: KEXDH_INIT Reserved Field

**Commit:** f2720b92
**File:** `network/ssh/src/main/java/ssg/legoflow/ssh/kex/KexInit.java` or relevant KEXDH_INIT code

### Problem
RFC 5656/7748 does NOT require a reserved field in KEXDH_INIT. Previous versions incorrectly included it.

### Fix
KEXDH_INIT is 37 bytes: `[type:1][length:4][point:32]` — NO reserved field.

### WARNING
Do NOT add back a reserved field. It was removed per RFC 5656 compliance.

---

## Test Status

| Test Class | Status | Notes |
|------------|--------|-------|
| SshRfc4253ComplianceTest | PASS | 10/10 tests |
| SshKexInitTest | PASS | |
| SshKexInitWireTest | PASS | |
| SshKexdhInitCaptureTest | PASS | 37 bytes without reserved field |
| SshAesGcmDecodeTest | PASS | Uses real interop keys |
| Aes128GcmExactKeysTest | PASS | Exact key material from interop |
| All transport tests | PASS | |
| SshOpenSshClientInteropTest | SKIP | Requires real OpenSSH server on port 2222 |
| SshKexInitComparisonTest | SKIP | Requires local proxy on port 2222 |
| SshReversedApproachTest | SKIP | Requires real OpenSSH server on port 2222 |

**Run interop tests:**
```bash
docker compose -f interop-tests/docker-compose.core.yml up -d sshd
./gradlew :lego-flow-ssh:test --tests "*Interop*"
```

---

## Build Commands

```bash
# Build SSH module
mvn compile -DskipTests -pl '!benchmarks'

# Run SSH unit tests only (no interop)
./gradlew :lego-flow-ssh:test --tests "ssg.legoflow.ssh.SshKexInit*" \
    --tests "ssg.legoflow.ssh.SshRfc4253*" \
    --tests "ssg.legoflow.ssh.transport.*" \
    --tests "ssg.legoflow.ssh.cipher.*"

# Full test suite (includes interop if server available)
./gradlew :lego-flow-ssh:test
```

---

## Git History Summary

```
f2720b92 fix: SSH client - remove reserved field from KEXDH_INIT, fix KEXINIT padding
bf391a47 fix: SSH interop - add readPacketSkipIgnore and document findings
dca712e1 fix: SSH interop - add ext-info-c extension and document findings
2911a3e9 fix: SSH strict KEX padding and KEXINIT format fixes
bef14ec9 fix: restore strict KEX padding and uncompressed EC point format
24ec0e17 fix: use compressed EC point format for ECDH (WRONG - reverted)
```

**Key Pattern:** This module has gone through multiple fix/revert cycles. The current HEAD (f2720b92) represents the CORRECT state. Any working directory changes that deviate from HEAD should be reviewed against this document.

---

## Protection Rules

1. **If a change reverts a documented fix → REVERT IT IMMEDIATELY**
2. **If you're unsure about a value (383 vs 380, compressed vs uncompressed) → CHECK THIS FILE FIRST**
3. **Do NOT re-analyze issues already documented here**
4. **When in doubt, compare with HEAD — the committed state is the source of truth**
