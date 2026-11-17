import struct
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms

# ===== MINA reference output =====
key64 = bytes.fromhex("030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bc")
aad4  = bytes.fromhex("0000000c")   # pktLen=12 (plaintext header)
plain = bytes.fromhex("48656c6c6f2c2043686143686132302d506f6c7931333035207465737421")
mina_body_ct = bytes.fromhex("075a5db411445f263b19fc55764e70678b3e1600057d50e950a067ed0d2d")
mina_tag = bytes.fromhex("0f750a4ddb95e1e68cd3abd7cd67c039")

k2 = key64[0:32]   # first32
k1 = key64[32:64]  # last32
seq = 1
nonce12 = bytes(11) + bytes([seq])  # 96-bit nonce, seq in last byte

def ks(key32, counter, n):
    n16 = struct.pack('<I', counter) + nonce12
    enc = Cipher(algorithms.ChaCha20(key32, n16), None).encryptor()
    return enc.update(b'\x00'*n) + enc.finalize()

print("=== BODY (K2=first32, counter=1) ===")
body_ks = ks(k2, 1, len(plain))
recon_body = bytes(p ^ c for p, c in zip(plain, body_ks))
print("match:", recon_body == mina_body_ct)

print("\n=== HEADER (try K1=last32 / K2=first32, counter=0 and 1) ===")
for label, key in [("K1=last32", k1), ("K2=first32", k2)]:
    for counter in [0, 1]:
        hdr_ks = ks(key, counter, 4)
        recon_hdr = bytes(a ^ b for a, b in zip(aad4, hdr_ks))
        print(f"{label} counter={counter}: recon_hdr={recon_hdr.hex()}")

# The header ciphertext is what MINA put on the wire (not captured above).
# But we can verify the Poly1305 tag, which depends on: polyKey + enc(aad) + enc(body).
# Let's compute the Poly1305 tag and compare to mina_tag.

# Pure-Python Poly1305 (RFC 8439)
def poly1305(key32, msg):
    def clamp(key):
        r = int.from_bytes(key[0:17], 'little')
        r &= 0x3ffffff0000000000000000000000000  # actually proper clamp below
        # proper clamp per RFC 8439
        r0 = int.from_bytes(key[0:4],'little') & 0x3ffffff
        r1 = int.from_bytes(key[4:8],'little') & 0x3ffff03
        r2 = int.from_bytes(key[8:12],'little') & 0x3ffc0ff
        r3 = int.from_bytes(key[12:16],'little') & 0x3f03fff
        r4 = int.from_bytes(key[16:20],'little') & 0x00fffff
        return (r0 | (r1<<26) | (r2<<52) | (r3<<78) | (r4<<104))
    p = 2**130 - 5
    r = clamp(key)
    s = int.from_bytes(key[16:32],'little')
    acc = 0
    # process 17-byte blocks
    i = 0
    while i < len(msg):
        block = msg[i:i+17]
        v = int.from_bytes(block,'little') + (1 << (8*len(block)))
        acc = (acc + v) % p
        acc = (acc * r) % p
        i += 17
    tag = (acc + s) % 2**128
    return tag.to_bytes(16,'little')

# polyKey = first 32 bytes of ChaCha20(K2, counter=0, nonce)
polykey = ks(k2, 0, 32)
print("\npolyKey:", polykey.hex())

# tag = Poly1305(polyKey, enc(aad) || enc(body))
enc_aad = bytes(a ^ b for a, b in zip(aad4, ks(k1, 0, 4)))   # header with K1 counter=0
enc_body = mina_body_ct
tag_input = enc_aad + enc_body
computed_tag = poly1305(polykey, tag_input)
print("computed tag:", computed_tag.hex())
print("MINA tag:    ", mina_tag.hex())
print("tag match:", computed_tag == mina_tag)
