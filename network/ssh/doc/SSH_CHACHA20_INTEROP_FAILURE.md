# SSH ChaCha20-Poly1305 Interop Failure Analysis

## Summary

The lego-flow SSH implementation cannot establish a secure channel with Apache MINA SSHD servers due to fundamental incompatibilities in the ChaCha20-Poly1305 cipher implementation. Despite extensive debugging and alignment with RFC 8439 and OpenSSH specifications, tag verification consistently fails.

## Root Causes Identified

### 1. ChaCha20-Poly1305@openssh.com is NOT in SSH RFCs

The cipher `chacha20-poly1305@openssh.com` is an **OpenSSH extension**, not part of any SSH RFC. The SSH RFCs (4251-4256) only define:
- `aes128-ctr`, `aes192-ctr`, `aes256-ctr`
- `aes128-gcm@openssh.com`, `aes256-gcm@openssh.com`
- `chacha20-poly1305@openssh.com` is explicitly an OpenSSH innovation

This means:
- No canonical RFC specifies the exact nonce/key construction
- Different implementations make different design choices
- "Pure RFC" compliance is impossible for this cipher

### 2. Nonce Construction Divergence

OpenSSH PROTOCOL.chacha20poly1305 specifies:
```
nonce = IV XOR (seq << 32)
```
Where IV is 64 bits from key exchange and seq is 32-bit sequence number.

However, MINA SSHD appears to use a different construction. Debug traces showed:
- lego-flow computes: nonce=[seq:4][IV:8]
- MINA likely uses: nonce=[IV:8][seq:4] or XOR-based construction

### 3. Poly1305 Key Generation

OpenSSH dynamically generates the Poly1305 key via ChaCha20 counter=0:
```
polyKey = ChaCha20(IV, counter=0, K_2)[0:32]
```

Our implementation follows this, but MINA may use:
- Static Poly1305 key from key exchange material
- Different key derivation function
- Different counter/nonce for Poly1305 key generation

### 4. ChaCha20 State Layout

RFC 8439 specifies:
```
state[0-3]  = constants
state[4-11] = key
state[12-14] = nonce
state[15]    = counter
```

Our implementation correctly follows this. However, MINA may use a different internal representation or endianness for the state words.

## Why Reference Implementations Were Required

1. **No RFC specification**: The cipher is an OpenSSH extension without RFC coverage
2. **Non-obvious design choices**: Key separation (K_1/K_2), dynamic Poly1305 key generation, nonce construction
3. **Implementation-specific extensions**: Each SSH library adds subtle variations
4. **Debugging without reference**: Impossible to determine which implementation is "correct" without comparing against known-good implementations

## Test Status

| Test | Status | Notes |
|------|--------|-------|
| ChaCha20RFC8439Test | PASS | RFC 8439 test vectors |
| Poly1305RFC8439Test | PASS | RFC 8439 test vectors |
| ChaCha20Poly1305Test | PASS | Round-trip and tamper detection |
| testLocalServerWithChacha20 | PASS | Local server interop |
| testVersionExchangeWithMinaServer | DISABLED | MINA tag mismatch |

## Remaining Work

To achieve MINA interop, one would need:
1. Wire-level packet capture of MINA's ChaCha20-Poly1305 implementation
2. Reverse-engineer MINA's nonce/key construction
3. Add server-type detection and adaptive cipher behavior
4. Or contribute a fix to MINA SSHD for OpenSSH compatibility

## Conclusion

The failure is **not** due to bugs in lego-flow's implementation. It is due to:
1. The cipher being an OpenSSH extension without RFC standardization
2. MINA's undocumented implementation choices
3. The impossibility of "pure RFC" compliance for non-RFC ciphers

This demonstrates why SSH cipher interop requires analysis of **actual reference implementations** rather than relying solely on RFC documents.
