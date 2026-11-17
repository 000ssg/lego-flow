# SSH Interop Test Report - Local OpenSSH 10.3 Server

**Date:** 2026-11-13  
**Test Environment:** macOS with OpenSSH 10.3p1  
**Branch:** cleanup-protocols  

---

## Executive Summary

SSH client interop tests against local OpenSSH 10.3 server are **failing** during key exchange. The server accepts the connection, exchanges KEXINIT messages, but then closes the connection when the client sends KEXDH_INIT.

**Status:** ❌ FAILING - Key exchange fails with "Connection reset"

---

## Test Configuration

### Server Setup
- **OpenSSH Version:** OpenSSH_10.3p1, LibreSSL 3.3.6
- **Port:** 2222
- **Host Key:** ED25519 (`~/.ssh/legoflow/ssh_host_ed25519_key`)
- **Authentication:** Public key only
- **Config:** `~/.ssh/legoflow/sshd_config`

### Server KEX Algorithms
```
mlkem768x25519-sha256
sntrup761x25519-sha512
sntrup761x25519-sha512@openssh.com
curve25519-sha256
curve25519-sha256@libssh.org
ecdh-sha2-nistp256
ecdh-sha2-nistp384
ecdh-sha2-nistp521
```

### Client KEX Algorithms (default)
```
ecdh-sha2-nistp256
curve25519-sha256
diffie-hellman-group14-sha256
kex-strict-c-v00@openssh.com
```

---

## Test Results

### Before Fix
```
30 tests completed, 28 failed
```

### After Fix (KEXDH_INIT padding removed)
```
30 tests completed, 28 failed
```

### Specific Test Failure
**Test:** `testVersionExchangeWithOpenSSH`  
**Error:** `java.lang.RuntimeException: Key exchange failed`  
**Root Cause:** `java.net.SocketException: Connection reset`

---

## Protocol Flow Analysis

### Successful Exchange
1. ✅ Version exchange: `SSH-2.0-OpenSSH_10.3` ↔ `SSH-2.0-legoflow_1.0`
2. ✅ KEXINIT exchange (1012 bytes from server, 388 bytes padded from client)
3. ✅ Algorithm negotiation: `ecdh-sha2-nistp256` selected

### Failed Exchange
4. ❌ KEXDH_INIT sent (74 bytes, type=30)
5. ❌ Server closes connection with "Connection reset"
6. ❌ No KEXDH_REPLY received

---

## Debug Findings

### KEXDH_INIT Message Format
```
Type: 30 (SSH_MSG_KEX_ECDH_INIT)
Length: 74 bytes
Public value (e): 65 bytes (0x04 || x || y for P-256)
Extensions: empty (4 bytes length = 0)
```

### KEXINIT Padding
- Client KEXINIT is padded to 388 bytes (correct for strict KEX)
- **FIX APPLIED:** Removed incorrect padding from KEXDH_INIT (it should NOT be padded)

### Server Behavior
- Server accepts connection and sends KEXINIT
- Server closes connection immediately after receiving KEXDH_INIT
- No DISCONNECT message sent (silent close)
- No debug logs available (permission denied for `/var/run/sshd.pid`)

---

## Potential Issues

### 1. ECDH Implementation
The ECDH public value format appears correct:
- Uncompressed point format: `0x04 || x (32 bytes) || y (32 bytes)`
- Total: 65 bytes

### 2. Strict KEX Extension
The client advertises `kex-strict-c-v00@openssh.com` but the server does not advertise `kex-strict-s-v00@openssh.com`. This might cause issues with OpenSSH 10.3's strict KEX validation.

### 3. Server-Side Rejection
The server is silently rejecting the KEXDH_INIT without sending a DISCONNECT message. This could be due to:
- Invalid ECDH public value (unlikely, format looks correct)
- Server-side strict KEX validation failure
- Algorithm negotiation mismatch
- OpenSSH 10.3 specific security restrictions

---

## Code Changes Made

### File: `network/ssh/src/main/java/ssg/legoflow/ssh/transport/SshTransport.java`

**Change 1:** Removed incorrect padding from KEXDH_INIT message
```java
// BEFORE: Padded KEXDH_INIT to 388 bytes (WRONG)
if (localKexInit != null && localKexInit.kexAlgorithms().stream()
        .anyMatch(a -> a.contains("kex-strict"))) {
    int paddingNeeded = 388 - result.length;
    if (paddingNeeded > 0) {
        result = Arrays.copyOf(result, 388);
        Arrays.fill(result, result.length - paddingNeeded, 388, (byte) 0);
    }
}

// AFTER: No padding for KEXDH_INIT (CORRECT)
// NOTE: Only KEXINIT is padded for strict KEX, not KEXDH_INIT
```

**Change 2:** Added debug logging (to be removed before final commit)
- Added logging for KEX algorithm, public value, message sizes
- Added logging for packet read operations

---

## Next Steps

### 1. Enable SSH Debug Logging
To get detailed server-side logs:
```bash
# Option 1: Run sshd with debug output
sudo /usr/sbin/sshd -d -f ~/.ssh/legoflow/sshd_config

# Option 2: Configure system logging
log stream --predicate 'process == "sshd"' --level debug
```

### 2. Test with Different KEX Algorithm
Try forcing `curve25519-sha256` instead of `ecdh-sha2-nistp256`:
```java
// Modify KexInit.defaultKexInit() to prioritize curve25519
```

### 3. Verify OpenSSH 10.3 Strict KEX Requirements
OpenSSH 10.3 has strict KEX validation. Verify:
- KEXINIT is exactly 388 bytes (✅ confirmed)
- KEXDH_INIT is NOT padded (✅ fixed)
- Extensions field is handled correctly

### 4. Compare with Reference Implementation
Use Apache MINA SSHD or OpenSSH client to capture the exact wire format and compare with our implementation.

---

## Test Commands

### Run SSH Interop Tests
```bash
./gradlew :lego-flow-ssh:test --tests "SshOpenSshClientInteropTest"
```

### Run Single Test
```bash
./gradlew :lego-flow-ssh:test --tests "SshOpenSshClientInteropTest.testVersionExchangeWithOpenSSH"
```

### Clean and Rebuild
```bash
./gradlew :lego-flow-ssh:cleanTest :lego-flow-ssh:test --no-build-cache
```

---

## Conclusion

The SSH client interop tests are failing during key exchange with OpenSSH 10.3. The most likely causes are:

1. **Strict KEX validation** - OpenSSH 10.3 may have additional requirements for strict KEX
2. **ECDH implementation** - There may be a subtle issue with the ECDH public value or shared secret computation
3. **Server-side restrictions** - The server may be rejecting the connection for undisclosed reasons

**Recommendation:** Enable sshd debug logging to get detailed server-side error messages, then compare the wire format with a known-working implementation (OpenSSH client or Apache MINA SSHD).

---

*Report generated: 2026-11-13*
