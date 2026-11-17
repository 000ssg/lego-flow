import struct
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms

# ===== MINA reference output (from Java run) =====
key64 = bytes.fromhex("030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bc")
iv8   = bytes(8)                    # all zeros (seq=0)
aad4  = bytes.fromhex("0000000c")   # pktLen=12
plain = bytes.fromhex("48656c6c6f2c2043686143686132302d506f6c7931333035207465737421")
mina_body_ct = bytes.fromhex("075a5db411445f263b19fc55764e70678b3e1600057d50e950a067ed0d2d")
mina_tag = bytes.fromhex("0f750a4ddb95e1e68cd3abd7cd67c039")

k_first = key64[0:32]
k_last  = key64[32:64]

def ks(key32, nonce12, counter, n):
    n16 = struct.pack('<I', counter) + nonce12
    enc = Cipher(algorithms.ChaCha20(key32, n16), None).encryptor()
    return enc.update(b'\x00'*n) + enc.finalize()

# MINA implied keystream (body)
mina_ks = bytes(p ^ c for p, c in zip(plain, mina_body_ct))
print("MINA body keystream[0:16]:", mina_ks[:16].hex())
print()

nonce12 = bytes(12)  # all zeros (iv=0, seq=0)
for label, key in [("first32", k_first), ("last32", k_last)]:
    for counter in [0, 1, 2, 3]:
        k = ks(key, nonce12, counter, len(plain))
        match = k == mina_ks
        print(f"key={label} counter={counter}: match={match}")
