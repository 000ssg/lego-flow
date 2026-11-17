import struct
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms

# Reference data from MINA Java run
key64 = bytes.fromhex("030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bc")
iv8   = bytes.fromhex("0000000000000001")   # seq=1
aad4  = bytes.fromhex("0000000c")           # pktLen=12
plain = bytes.fromhex("48656c6c6f2c2043686143686132302d506f6c7931333035207465737421")
mina_body_ct = bytes.fromhex("075a5db411445f263b19fc55764e70678b3e1600057d50e950a067ed0d2d")
mina_tag = bytes.fromhex("0f750a4ddb95e1e68cd3abd7cd67c039")

k2 = key64[0:32]   # body key (MINA: first 32)
k1 = key64[32:64]  # header key (MINA: last 32)

def chacha_keystream(key32, nonce12, counter, nbytes):
    n16 = struct.pack('<I', counter) + nonce12
    enc = Cipher(algorithms.ChaCha20(key32, n16), None).encryptor()
    return enc.update(b'\x00'*nbytes) + enc.finalize()

# MINA's implied keystream for the body
mina_ks = bytes(p ^ c for p, c in zip(plain, mina_body_ct))
print("MINA body keystream[0:16]:", mina_ks[:16].hex())
print()

# Hypothesis: nonce12 = [0*8, seq_le(4)]  (96-bit nonce = seq in low 32 bits)
seq = 1
nonce_seq = bytes(8) + struct.pack('<I', seq)   # 00000000 00000000 00000001
print("nonce12 (seq in low32):", nonce_seq.hex())
print()

for label, key in [("K2 (first32)", k2), ("K1 (last32)", k1)]:
    for counter in [0, 1, 2, 3]:
        ks = chacha_keystream(key, nonce_seq, counter, 64)
        match = ks[:len(plain)] == mina_ks
        print(f"{label} counter={counter}: match={match}  ks[0:8]={ks[:8].hex()}")
    print()
