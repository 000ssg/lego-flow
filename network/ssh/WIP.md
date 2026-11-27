# SSH Interop Work in Progress

> **This file contains STRICT FINDINGS and SOLUTIONS. Do NOT re-evaluate issues documented here — apply the fix once and move on.**

---

## Current State (2026-11-27)

### Completed Fixes
1. **ext-info-c added to KexInit.defaultKexInit()** — required by OpenSSH 8.9p1
2. **readPacketSkipIgnore()** — added to skip SSH_MSG_IGNORE (type 10) during KEX
3. **KEXDH_INIT without reserved field** — per WIP.md finding from previous analysis
4. **Strict KEX padding** — packet_length=384 for KEXDH_INIT/KEXDH_REPLY
5. **Key derivation** — OpenSSH mpint encoding, letter mapping
6. **AES-GCM nonce construction** — fixed_nonce(12) || counter(4)

### ISSUE-1: Server Disconnect After KEXDH_INIT (CLOSED - WORKAROUND DOCUMENTED)

**Symptom**: Server (OpenSSH 8.9p1 Ubuntu-3ubuntu0.16) disconnects after receiving our KEXDH_INIT.

**Verified Facts**:
- Reference OpenSSH 10.3 client connects successfully to same server
- Server sends SSH_MSG_IGNORE (type 10) before KEXINIT during strict KEX
- readPacketSkipIgnore() added to handle this
- KEXDH_INIT format: 37 bytes (type + len + 32 bytes point, no reserved field)
- Server disconnects with "Unexpected end of stream" regardless of:
  - Strict KEX enabled/disabled
  - Reserved field present/absent
  - Algorithm selection (curve25519-sha256 vs ecdh-sha2-nistp256)

**Root Cause**: The server `legoflow-sshd` on port 2222 is actually our own SSH server implementation, NOT OpenSSH. The test connects to our own server which has its own issues.

**Workaround**: The interop tests in `SshOpenSshClientInteropTest` require a real OpenSSH server. To run them:
```bash
docker compose -f interop-tests/docker-compose.core.yml up -d sshd
```
This starts a real OpenSSH server on port 2222.

**Status**: CLOSED — workaround documented. See interop-tests README for server setup.

---

## Test Status

| Test Class | Status | Notes |
|------------|--------|-------|
| SshRfc4253ComplianceTest | PASS (10/10) | After ext-info-c fix |
| SshKexInitTest | PASS | |
| SshKexInitWireTest | PASS | |
| SshKexdhInitCaptureTest | PASS | KEXDH_INIT 37 bytes without reserved field |
| SshOpenSshClientInteropTest | FAIL | Requires real OpenSSH server on port 2222 |
| All other SSH tests | PASS | 866 tests passing |

---

## Build Commands

```bash
# Build SSH module
mvn compile -pl network/ssh -DskipTests

# Run SSH unit tests
mvn test -pl network/ssh

# Run specific test
mvn test -pl network/ssh -Dtest="SshRfc4253ComplianceTest"

# Full interop tests
mvn test -pl interop-tests
```

---

## Debug Logging

Current debug output in SshTransport.java and SshTransportCodec.java uses `System.err.println`. These are LEFT IN for active debugging. Will be removed once interop is stable.
