#!/usr/bin/env python3
"""Parse KEXINIT from test output."""
import struct

# From test output, the remote KEXINIT first 50 bytes are:
# [20, 59, -118, -14, -94, 40, 28, -59, 38, 79, 35, -2, 41, -69, -117, 67, -49, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]
# Convert to unsigned bytes
first_bytes = [20, 59, 138, 242, 162, 40, 28, 197, 38, 79, 35, 254, 41, 187, 139, 67, 207, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

print(f"Message type: {first_bytes[0]}")
print(f"Cookie: {first_bytes[1:17].hex()}")

# The 4 bytes after cookie are: [0, 0, 1, 3]
# But wait - these are the first 4 bytes AFTER the cookie
# Let me check if the cookie is actually 16 bytes

# Actually, looking at the bytes more carefully:
# Position 0: 20 (message type)
# Positions 1-16: cookie (16 bytes)
# Position 17-20: kex_algorithms length (4 bytes)
# Position 21+: kex_algorithms string

kex_len_bytes = first_bytes[17:21]
kex_len = struct.unpack('>I', bytes(kex_len_bytes))[0]
print(f"KEX alg length: {kex_len}")
print(f"KEX alg length bytes: {kex_len_bytes}")

# The kex algorithms start at position 21
kex_start = bytes(first_bytes[21:21+min(50, len(first_bytes)-21)])
print(f"KEX alg start: {kex_start}")

# Let's parse more carefully
# After cookie (16 bytes), we have:
# - kex_algorithms (4 bytes length + string)
# - host_key_algorithms (4 bytes length + string)
# etc.

pos = 17
print(f"\nParsing from position {pos}:")
print(f"  Bytes: {first_bytes[pos:pos+10]}")

# The issue is that the bytes [0, 0, 1, 3] are being read as the kex_algorithms length
# But they should be part of the cookie or something else

# Let me re-examine the first 50 bytes
print(f"\nAll 50 bytes: {first_bytes}")
print(f"As hex: {bytes(first_bytes[:50]).hex()}")