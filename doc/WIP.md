# WIP: SSH Interop Testing & Fixing

## Plan
1. **Phase 1**: Ensure interop tests are correct — run with reference client (MINA) against OpenSSH server
2. **Phase 2**: Fix lego-flow SSH client to match reference client behavior
3. **Phase 3**: Ensure lego-flow SSH server works with reference clients

## Phase 1: Reference Client Verification
- [ ] Start OpenSSH server via Docker
- [ ] Run interop tests with MINA reference client
- [ ] Verify all tests pass (baseline)

## Phase 2: Lego-Flow Client Fix
- [x] Run lego-flow client against OpenSSH server
- [x] Identify failures
- [x] Fix key derivation letter mapping
- [x] Fix nonce counter offset
- [ ] Fix remaining AEAD tag mismatch
- [ ] Re-verify against MINA baseline

## Phase 3: Lego-Flow Server Compliance
- [ ] Run reference clients against lego-flow server
- [ ] Fix server implementation
- [ ] Verify compliance

## Current Status
- OpenSSH server: RUNNING on port 2222 (OpenSSH_8.9p1 Ubuntu)
- Docker: NOT NEEDED (host OpenSSH server)
- Reference client (MINA): AVAILABLE in interop-tests

## Key Findings
- **Fixed**: Strict KEX padding — 383 bytes payload per RFC 8701
- **Fixed**: Key derivation letter mapping per OpenSSH kex.c:
  - `'A'` = C2S IV, `'B'` = S2C IV, `'C'` = C2S key, `'D'` = S2C key
- **Fixed**: AES-GCM nonce counter — OpenSSH uses `initialCounter + seq + 1`
  (increments IV by 1 per packet via `EVP_CTRL_GCM_IV_GEN`)
- **Fixed**: Cipher sequence number reset after NEWKEYS
- **Known**: AEAD tag mismatch on first server→client packet after cipher switch
  - Key derivation verified correct via Python test
  - Nonce construction verified correct
  - AAD construction verified correct
  - Remaining issue: OpenSSH's `EVP_CTRL_GCM_SET_IV_FIXED` may do additional nonce manipulation

## Test Results
- Unit tests: ALL PASSING (KexInitTest, SshKexInitTest, SshKexInitWireTest,
  SshWireFormatComplianceTest, SshTransportKeyDerivationTest, SshReversedApproachTest)
- Interop tests: 27/30 FAILING (AEADBadTagException)
  - testVersionExchangeWithOpenSSH: FAIL (AEAD tag mismatch)
  - testClientConnectsToOpenSSH: FAIL (AEAD tag mismatch)
  - All auth/exec tests fail at connection stage

## Next Steps
1. Investigate OpenSSH's `EVP_CTRL_GCM_SET_IV_FIXED` behavior
2. Check if IV is used differently than expected
3. Consider using OpenSSL's GCM IV generation directly
