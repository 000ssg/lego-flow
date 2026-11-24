# SSH Interop Work in Progress

## Current Blocker: AES-GCM Tag Mismatch

### Problem
All interop tests fail with "AES-128-GCM decryption failed: Tag mismatch" when connecting to OpenSSH server (Docker container `ssh-interop-server` on port 2222).

### Root Cause Analysis
- Exchange hashes match between client and server
- Shared secrets match
- But encryption keys are completely different:
  - KEX derives: `C2S key=8d 65 f0 5b...`, `S2C key=...`
  - AES128GCM receives: `key=[-12, 12, 66, -12...]`, `iv=[32, 105, -84, -127...]`
  - Nonces are completely different between client and server

### Key Findings
1. **Cipher works in isolation** - `SshAesGcmRoundTripTest` passes
2. **Key derivation tests pass** - `SshOpenSshKeyDerivationTest`, `SshTransportKeyDerivationTest` pass
3. **Debug test passes** - `SshOpenSshDebugTest#compareWithReferenceClient` passes (but only does KEX, not full encryption)
4. **Interop test fails** - All 30 interop tests fail with AES-GCM tag mismatch

### What's Different
- Client AAD: `[0, 0, 1, 48]` (packetLen=384)
- Server expects different AAD (causing tag mismatch)
- Nonces are completely different, indicating different keys

### Hypothesis
The Docker server `ssh-interop-server` might be using a custom SSH server implementation instead of OpenSSH, or there's a configuration difference causing different key derivation.

### Verification Needed
1. Confirm server implementation - run `strings /usr/sbin/sshd | grep -i openssh` in container
2. Add server-side debug output to trace key derivation (may require restarting server)
3. Compare KEXINIT bytes sent by client vs what server expects
4. Verify session_id matches between client and server

### Files Modified
- `network/ssh/src/main/java/ssg/legoflow/ssh/cipher/Aes128Gcm.java` - Fixed IV size to 16 bytes, nonce construction
- `network/ssh/src/main/java/ssg/legoflow/ssh/transport/SshTransport.java` - Key derivation, padding, strict KEX
- `network/ssh/src/main/java/ssg/legoflow/ssh/kex/EcdhSha2Nistp256.java` - Exchange hash computation
- `network/ssh/src/main/java/ssg/legoflow/ssh/kex/KexInit.java` - firstKexPacketFollows, ext-info-c
- `network/ssh/src/main/java/ssg/legoflow/ssh/transport/SshTransportCodec.java` - deriveKey fix
- `network/ssh/src/main/java/ssg/legoflow/ssh/transport/SshVersion.java` - Version string fix
- `network/ssh/src/main/java/ssg/legoflow/ssh/client/SshClient.java` - encode(false) fix

### New Tests Added
- `SshAesGcmRoundTripTest.java` - Cipher encryption/decryption verification
- `SshOpenSshDebugTest.java` - Reference OpenSSH client comparison

### Next Steps
1. Investigate server implementation
2. Compare exact KEXINIT bytes between client and reference
3. Add server-side key derivation tracing
4. Verify nonce construction matches OpenSSH exactly

---

## Previous Fixes (Already Committed)

### KEXDH_INIT Wire Format
- Removed reserved field from KEXDH_INIT (was 74 bytes, now 70 bytes)
- OpenSSH reference uses format: `[MSG][Q_C_len][Q_C]` without reserved field

### Padding Formula
- Fixed padding calculation to ensure `wire_length % 8 == 0`
- For KEXDH_INIT (payload=70): packet_length=76, padding_length=5, wire_length=80

### Exchange Hash Computation
- Fixed to write Q_S before Q_C in exchange hash
- Fixed toLengthPrefixed method to use proper ByteBuffer

### Key Derivation
- Fixed key derivation to use 'A'=C2S IV, 'B'=S2C IV, 'C'=C2S key, 'D'=S2C key
- Fixed weNeed calculation for AEAD ciphers (removed macKeyLength)
- Fixed macKeyLength to return 0 for AEAD ciphers

### Nonce Construction
- Fixed to use `fixed_nonce(12) || (initial_counter + seq)(4)` per OpenSSH
- Changed IV size from 12 to 16 bytes

### Strict KEX
- Set firstKexPacketFollows = false (server doesn't advertise kex-strict-c-v00)
- Added kex-strict-c-v00@openssh.com to client algorithms

### Version String
- Changed from "SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.18" to "SSH-2.0-legoflow_1.0"
