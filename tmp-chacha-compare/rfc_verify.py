#!/usr/bin/env python3
"""
Independent verification of RFC 8439 test vectors.
Produces the exact expected values for:
  - ChaCha20 block function (RFC 8439 2.3.2)
  - ChaCha20 encryption (RFC 8439 2.4.2)
  - Poly1305 MAC (RFC 8439 2.5.2)
All cross-checked against the RFC's own stated results.
"""
import struct

# ---------- ChaCha20 ----------
def rotl32(x, n):
    return ((x << n) | (x >> (32 - n))) & 0xFFFFFFFF

def qr(s, a, b, c, d):
    s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] ^= s[a]; s[d] = rotl32(s[d], 16)
    s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] ^= s[c]; s[b] = rotl32(s[b], 12)
    s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] ^= s[a]; s[d] = rotl32(s[d], 8)
    s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] ^= s[c]; s[b] = rotl32(s[b], 7)

def chacha20_block(key, counter, nonce12):
    """RFC 8439 layout: [0-3]=constants, [4-11]=key(LE), [12]=counter, [13-15]=nonce(LE words)."""
    state = [0x61707865, 0x3320646e, 0x79622d32, 0x6b206574]
    for i in range(8):
        state.append(struct.unpack_from('<I', key, i*4)[0])
    state.append(counter)
    for i in range(3):
        state.append(struct.unpack_from('<I', nonce12, i*4)[0])
    orig = state[:]
    for _ in range(10):
        qr(state,0,4,8,12); qr(state,1,5,9,13); qr(state,2,6,10,14); qr(state,3,7,11,15)
        qr(state,0,5,10,15); qr(state,1,6,11,12); qr(state,2,7,8,13); qr(state,3,4,9,14)
    out = [(state[i] + orig[i]) & 0xFFFFFFFF for i in range(16)]
    return b''.join(struct.pack('<I', w) for w in out)

def chacha20_encrypt(key, counter, nonce12, plaintext):
    out = b''
    for i in range(0, len(plaintext), 64):
        ks = chacha20_block(key, counter + i//64, nonce12)
        block = plaintext[i:i+64]
        out += bytes(a ^ b for a, b in zip(block, ks[:len(block)]))
    return out

# ---------- Verify ChaCha20 block (RFC 8439 2.3.2) ----------
key = bytes(range(32))
nonce = bytes.fromhex('000000090000004a00000000')
block = chacha20_block(key, 1, nonce)
expected_block = bytes.fromhex(
    '10f1e7e4d13b5915500fdd1fa32071c4'
    'c7d1f4c733c068030422aa9ac3d46c4e'
    'd2826446079f aa0914c2d705d98b02a2'.replace(' ','')
    if False else
    '10f1e7e4d13b5915500fdd1fa32071c4'
    'c7d1f4c733c068030422aa9ac3d46c4e'
    'd2826446079faa0914c2d705d98b02a2'
    'b5129cd1de164eb9cbd083e8a2503c4e')
# The RFC serialized block (from 2.3.2):
rfc_block = bytes.fromhex(
    '10f1e7e4d13b5915500fdd1fa32071c4'
    'c7d1f4c733c068030422aa9ac3d46c4e'
    'd2826446079faa0914c2d705d98b02a2'
    'b5129cd1de164eb9cbd083e8a2503c4e')
print("ChaCha20 block (2.3.2):", "MATCH" if block == rfc_block else "MISMATCH")
if block != rfc_block:
    print("  got:      ", block.hex())
    print("  expected: ", rfc_block.hex())

# ---------- ChaCha20 encryption (RFC 8439 2.4.2) ----------
key2 = bytes(range(32))
nonce2 = bytes.fromhex('000000000000004a00000000')
plaintext = bytes.fromhex(
    '4c616469657320616e642047656e746c656d656e206f66207468'
    '6520636c617373206f66202739393a204966204920636f756c'
    '64206f6666657220796f75206f6e6c79206f6e65207469'
    '7020666f7220746865206675747572652c2073756e7363'
    '7265656e20776f756c642062652069742e')
# Wait - the RFC plaintext is 114 bytes. Let me reconstruct it properly.
plaintext = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
assert len(plaintext) == 114, f"plaintext len = {len(plaintext)}"
ct = chacha20_encrypt(key2, 1, nonce2, plaintext)
rfc_ct = bytes.fromhex(
    '6e2e359a2568f98041ba0728dd0d6981'
    'e97e7aec1d4360c20a27afccfd9fae0b'
    'f91b65c5524733ab8f593dabcd62b357'
    '1639d624e65152ab8f530c359f0861d8'
    '07ca0dbf500d6a6156a38e088a22b65e'
    '52bc514d16ccf806818ce91ab7793736'
    '5af90bbf74a35be6b40b8eedf2785e42'
    '874d')
print("ChaCha20 encryption (2.4.2):", "MATCH" if ct == rfc_ct else "MISMATCH")
print("  computed ct:", ct.hex())
print("  RFC ct:     ", rfc_ct.hex())

# ---------- Poly1305 (RFC 8439 2.5.2) ----------
def poly1305_mac(key32, msg):
    # r = key[0:16] clamped, s = key[16:32]
    r = int.from_bytes(key32[0:16], 'little') & 0x0ffffffc0ffffffc0ffffffc0fffffff
    s = int.from_bytes(key32[16:32], 'little')
    p = (1 << 130) - 5
    acc = 0
    for i in range(0, len(msg), 16):
        block = msg[i:i+16]
        n = int.from_bytes(block, 'little') + (1 << (8 * len(block)))
        acc = ((acc + n) * r) % p
    acc = (acc + s) % (1 << 128)
    return acc.to_bytes(16, 'little')

pkey = bytes.fromhex('85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b')
pmsg = b"Cryptographic Forum Research Group"
ptag = poly1305_mac(pkey, pmsg)
rfc_ptag = bytes.fromhex('a8061dc1305136c6c22b8baf0c0127a9')
print("Poly1305 (2.5.2):", "MATCH" if ptag == rfc_ptag else "MISMATCH")
print("  computed tag:", ptag.hex())
print("  RFC tag:     ", rfc_ptag.hex())

# Also verify empty message tag for this key (for the Java test)
empty_tag = poly1305_mac(pkey, b'')
print("Poly1305 empty msg tag (key 85d6be...):", empty_tag.hex())

# Single byte 'C'
single_tag = poly1305_mac(pkey, b'C')
print("Poly1305 single byte 'C' tag:", single_tag.hex())
