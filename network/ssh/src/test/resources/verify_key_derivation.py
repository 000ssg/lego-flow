#!/usr/bin/env python3
"""Verify SSH key derivation for aes128-gcm@openssh.com"""
import hashlib
import struct

def derive_key(km, h, c, length, session_id):
    """OpenSSH key derivation per cipher-aes-gcm.c"""
    md = hashlib.sha256()
    mdsz = md.digest_size
    total = (length + mdsz - 1) // mdsz
    result = bytearray(total * mdsz)
    chain = bytearray(total * mdsz)

    # First hash: K1 = HASH(K || H || "A" || session_id)
    md.update(km)
    md.update(h)
    md.update(bytes([ord(c)]))
    md.update(session_id if session_id else b'')
    result[:mdsz] = md.digest()
    chain[:mdsz] = result[:mdsz]

    # Chained expansion
    for i in range(1, total):
        md = hashlib.sha256()
        md.update(km)
        md.update(h)
        md.update(chain[:i * mdsz])
        result[i * mdsz:(i + 1) * mdsz] = md.digest()
        chain[i * mdsz:(i + 1) * mdsz] = result[i * mdsz:(i + 1) * mdsz]

    return bytes(result[:length])

# Test vectors from the test run
shared_secret = bytes.fromhex('f2911f0c493222d4171b2d6b997c4b626cd1122f4bdf8c729bebb10f166298f0')
exchange_hash = bytes.fromhex('83f7ae652c07e52d1f4173462d4d789eed8548c858a3707f689e3b8234439d6e')
session_id = exchange_hash

# Derive keys
weNeed = 32

iv_c2s = derive_key(shared_secret, exchange_hash, 'A', weNeed, session_id)
iv_s2c = derive_key(shared_secret, exchange_hash, 'B', weNeed, session_id)
key_c2s = derive_key(shared_secret, exchange_hash, 'C', weNeed, session_id)
key_s2c = derive_key(shared_secret, exchange_hash, 'D', weNeed, session_id)

print(f"IV C2S (first 12 bytes): {iv_c2s[:12].hex()}")
print(f"IV S2C (first 12 bytes): {iv_s2c[:12].hex()}")
print(f"Key C2S (first 16 bytes): {key_c2s[:16].hex()}")
print(f"Key S2C (first 16 bytes): {key_s2c[:16].hex()}")

# Extract fixed_nonce and initial_counter
fixed_nonce_c2s = iv_c2s[:8]
initial_counter_c2s = struct.unpack('>I', iv_c2s[8:12])[0]
fixed_nonce_s2c = iv_s2c[:8]
initial_counter_s2c = struct.unpack('>I', iv_s2c[8:12])[0]

print(f"\nFixed nonce C2S: {fixed_nonce_c2s.hex()}")
print(f"Initial counter C2S: {initial_counter_c2s}")
print(f"Fixed nonce S2C: {fixed_nonce_s2c.hex()}")
print(f"Initial counter S2C: {initial_counter_s2c}")

# Expected from test output
print("\n--- Expected from test ---")
print("Expected C2S key: 22fa1c8eee65ab7b1cc7a1060fc7fffe")
print("Expected C2S IV: 8b7b5e91b657ee623f3b782a")
print("Expected S2C key: a4ca1e4ecd24afe771f7191f85fc049d")
print("Expected S2C IV: 74232f980af6a43fbe83359c")

print("\n--- Computed ---")
print(f"Computed C2S key: {key_c2s[:16].hex()}")
print(f"Computed C2S IV: {iv_c2s[:12].hex()}")
print(f"Computed S2C key: {key_s2c[:16].hex()}")
print(f"Computed S2C IV: {iv_s2c[:12].hex()}")

print("\n--- Match? ---")
print(f"C2S key match: {key_c2s[:16] == bytes.fromhex('22fa1c8eee65ab7b1cc7a1060fc7fffe')}")
print(f"C2S IV match: {iv_c2s[:12] == bytes.fromhex('8b7b5e91b657ee623f3b782a')}")
print(f"S2C key match: {key_s2c[:16] == bytes.fromhex('a4ca1e4ecd24afe771f7191f85fc049d')}")
print(f"S2C IV match: {iv_s2c[:12] == bytes.fromhex('74232f980af6a43fbe83359c')}")
