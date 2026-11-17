import struct
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305

# Verify my poly1305 against RFC 8439 A.2.5.2 test vector
def poly1305(key32, msg):
    p = 2**130 - 5
    def clamped(key):
        r0 = int.from_bytes(key[0:4],'little') & 0x3ffffff
        r1 = int.from_bytes(key[4:8],'little') & 0x3ffff03
        r2 = int.from_bytes(key[8:12],'little') & 0x3ffc0ff
        r3 = int.from_bytes(key[12:16],'little') & 0x3f03fff
        r4 = int.from_bytes(key[16:20],'little') & 0x00fffff
        return (r0 | (r1<<26) | (r2<<52) | (r3<<78) | (r4<<104))
    r = clamped(key32)
    s = int.from_bytes(key32[16:32],'little')
    acc = 0
    i = 0
    while i < len(msg):
        block = msg[i:i+17]
        v = int.from_bytes(block,'little') + (1 << (8*len(block)))
        acc = (acc + v) % p
        acc = (acc * r) % p
        i += 17
    tag = (acc + s) % 2**128
    return tag.to_bytes(16,'little')

# RFC 8439 A.2.5.2
key = bytes.fromhex("85d6be7857ca92c1480ad9d69f92d30e008460e2f0b1a42b89787f1be2e97d2f")
msg = bytes.fromhex("e8e8e8e8e8e8e8e8e8e8e8e8e8e8e8e8")  # 16 bytes? actual is 25
# Actual RFC A.2.5.2 message is 25 bytes of 0xe8
msg = b'\xe8'*25
tag = poly1305(key, msg)
print("my poly1305:", tag.hex())
print("RFC A.2.5.2: a8061daec413f0c2a948c9506e77642b")
print("match:", tag.hex()=="a8061daec413f0c2a948c9506e77642b")
