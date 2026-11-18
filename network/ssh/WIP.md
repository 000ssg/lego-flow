# SSH Interop Debugging Notes

## Goal
Fix SSH interop tests by comparing wire bytes between reference client (OpenSSH) and lego-flow client.

## Environment
- Docker container: `interop-tests-sshd:latest` on port 2222
- User: legoflow, password: legoflow

## Findings

### 1. Server KEXINIT Format (1108 bytes)
- Includes `kex-strict-s-v00@openssh.com`
- Contains many algorithms (curve25519, ecdh, etc.)
- Length: 1108 bytes (with padding)

### 2. Client KEXINIT Format (383 bytes)
- Must include `kex-strict-c-v00@openssh.com` for strict KEX
- Must be padded to 383 bytes with random padding
- Padding length = 0 for strict KEX

### 3. Current Issue
- Server closes connection after receiving client KEXINIT
- Standard SSH client works fine
- Need to compare exact wire format

## Next Steps
1. Capture standard SSH client KEXINIT bytes
2. Compare with lego-flow KEXINIT bytes
3. Identify format differences
4. Fix lego-flow to match reference format
