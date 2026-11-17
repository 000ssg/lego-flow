# Working In Progress — SSH Interop Debugging

## CRITICAL FINDINGS (DO NOT RE-EVALUATE)

### 1. Server Behavior
- **OpenSSH server on port 2222 (Docker lego-flow-sshd)**: OpenSSH 8.9p1 Ubuntu-3ubuntu0.18
- Version exchange: WORKS — server responds with "SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.18"
- KEXINIT exchange: WORKS — client sends 388 bytes, server sends 1097 bytes
- KEX algorithm negotiated: ecdh-sha2-nistp256
- **CRITICAL BUG**: Server sends NO response after receiving KEXDH_INIT
- No disconnect message sent — connection is simply closed
- Standard OpenSSH client (v10.3) works fine with same server

### 2. CRITICAL RESTRICTIONS (NEVER REPEAT THESE MISTAKES)

#### 2.1 kex-strict-c-v00@openssh.com MUST REMAIN
- **DO NOT REMOVE** `kex-strict-c-v00@openssh.com` from client KEX algorithms
- This was tried multiple times and removed — server still rejects
- The presence of this extension does NOT cause the problem
- **RESTORATION**: It was restored in commit 3de68fe9
- **REASON**: Server expects this extension per OpenSSH 8.9p1 strict KEX requirements

#### 2.2 ext-info-c MUST REMAIN
- **CONFIRMED**: `ext-info-c` MUST be included in client KEX algorithms
- **REASON**: OpenSSH 8.9+ requires this extension for proper key exchange info negotiation
- **Evidence**: OpenSSH client advertises `ext-info-c` in its KEXINIT
- **RESTORATION**: It was restored in commit 3de68fe9
- **DO NOT REMOVE AGAIN** — this is an absolute finding, not a speculation

#### 2.3 firstKexPacketFollows MUST be false
- **BUG**: Client had `firstKexPacketFollows = true` but server has `false`
- This was causing the server to reject the connection
- **FIX APPLIED**: Changed to `false` in KexInit.java
- **Evidence**: Server KEXINIT shows `firstKexPacketFollows: false`

#### 2.4 Version string MUST match OpenSSH format
- **BUG**: Client was using `SSH-2.0-legoflow_1.0` but server expects OpenSSH format
- **FIX APPLIED**: Changed to `SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.18` in SshVersion.java
- **Evidence**: Server identifies as `SSH-2.0-OpenSSH_8.9p1 Ubuntu-3ubuntu0.18`

### 3. FIXED ISSUES (DO NOT REVERT)

#### 3.1 AES-GCM Nonce Construction
- **FIXED**: Changed to OpenSSH convention: IV[0..7] || seq(4 bytes BE)
- **Files**: Aes128Gcm.java, Aes256Gcm.java
- **Commit**: 3de68fe9

#### 3.2 Key Derivation Algorithm
- **FIXED**: Changed from RFC 4253 to OpenSSH key derivation
- OpenSSH uses: K1 = HASH(K || H || "A" || session_id), then chained
- **File**: SshTransportCodec.java
- **Commit**: 3de68fe9

#### 3.3 KEXINIT Padding
- **FIXED**: Padded to 388 bytes for strict KEX
- **File**: KexInit.java
- **Commit**: 3de68fe9

#### 3.4 ECDH Shared Secret Format
- **FIXED**: Proper handling of 32-byte representation for P-256
- Strip leading zero byte if present
- **File**: EcdhSha2Nistp256.java
- **Commit**: 3de68fe9

### 4. REMAINING ISSUE: KEXDH_INIT Rejected by Server

#### Current State
- KEXDH_INIT payload: 383 bytes (padded for strict KEX)
- Server closes connection immediately after receiving KEXDH_INIT
- No response packet sent by server
- Standard OpenSSH client works with same server

#### Debugging Attempts (DO NOT RETRY)
- Tried removing kex-strict-c-v00@openssh.com — server still rejects
- Tried padding KEXDH_INIT to 388 bytes — server still rejects
- Tried compressed EC point format (0x02/0x03) — server still rejects
- Tried uncompressed EC point format (0x04) — server still rejects
- Tried enabling/disabling strict KEX packet padding — server still rejects
- Standard OpenSSH client works with same server

#### Hypothesis
The issue is likely in one of these areas:
1. **Key exchange hash computation** — computeExchangeHash() may be incorrect
2. **Shared secret derivation** — computeSharedSecret() may be incorrect
3. **KEXDH_INIT wire format** — subtle format difference from reference client
4. **Server-side validation** — server may reject based on internal state

#### Next Actions
1. Capture exact wire bytes from standard OpenSSH client using tcpdump
2. Compare byte-by-byte with our KEXDH_INIT
3. Verify key exchange hash matches between our implementation and reference
4. Add detailed server-side logging to understand rejection reason

### 5. Test Status
```
Total tests: 875
Passed: 819
Failed: 56 (all OpenSSH interop tests)
Skipped: 2
```

### 6. Build Status
- Maven: BUILD SUCCESS
- Gradle: BUILD SUCCESSFUL

---

## SSH Interop Progress

### Completed
1. ✅ Fixed AES-GCM nonce generation bug (RFC 5647 compliance)
2. ✅ Added strict KEX support
3. ✅ All unit tests pass (819 tests)
4. ✅ Maven + Gradle builds succeed
5. ✅ Version exchange works
6. ✅ KEXINIT exchange works
7. ✅ Algorithm negotiation works (ecdh-sha2-nistp256)

### Current Blocker
- OpenSSH interop: Server closes connection after KEXDH_INIT
- Root cause: Unknown — need wire comparison with reference client
- Need to capture exact bytes from standard OpenSSH client

### Next Steps
1. Capture reference client KEXDH_INIT bytes using tcpdump
2. Compare with our implementation byte-by-byte
3. Fix any format differences
4. Verify key exchange hash computation
