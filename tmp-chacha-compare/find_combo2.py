import struct
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms

# ===== MINA reference output (seq=1, iv8=0000000000000001) =====
key64 = bytes.fromhex("030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bc")
aad4  = bytes.fromhex("0000000c")
plain = bytes.fromhex("48656c6c6f2c2043686143686132302d506f6c7931333035207465737421")
mina_body_ct = bytes.fromhex("075a5db411445f263b19fc55764e70678b3e1600057d50e950a067ed0d2d")
mina_tag = bytes.fromhex("0f750a4ddb95e1e68cd3abd7cd67c039")

k_first = key64[0:32]
k_last  = key64[32:64]

def ks(key32, nonce12, counter, n):
    n16 = struct.pack('<I', counter) + nonce12
    enc = Cipher(algorithms.ChaCha20(key32, n16), None).encryptor()
    return enc.update(b'\x00'*n) + enc.finalize()

mina_ks = bytes(p ^ c for p, c in zip(plain, mina_body_ct))
print("MINA body keystream[0:16]:", mina_ks[:16].hex())
print()

# CORRECT nonce: 96-bit = state[13],state[14],state[15] each LE.
# state[13]=0, state[14]=0, state[15]=unpackIntLE(iv,4).
# For iv=0000000000000001 (seq=1 BE), unpackIntLE(iv,4)=0x01000000 -> LE bytes 00 00 00 01.
# So nonce12 = 11 zero bytes + [seq]  (seq in the LAST byte)
seq = 1
nonce12 = bytes(11) + bytes([seq])
print("nonce12 (corrected):", nonce12.hex())
print()

for label, key in [("first32 (body)", k_first), ("last32 (header)", k_last)]:
    for counter in [0, 1, 2, 3]:
        k = ks(key, nonce12, counter, len(plain))
        match = k == mina_ks
        print(f"{label} counter={counter}: match={match}")
