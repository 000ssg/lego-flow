#!/usr/bin/env python3
"""Parse the actual KEXINIT from test output."""
import struct

# From test output:
# [CLIENT] KEXINIT first 50 bytes: [20, 125, 18, -91, -64, 13, -120, -64, 31, -38, -76, -99, 117, -104, 78, -88, 45, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]
# Convert to unsigned bytes
first_bytes = [20, 125, 18, 165, 192, 13, 136, 192, 31, 218, 180, 157, 117, 152, 78, 168, 45, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

print(f"Message type: {first_bytes[0]}")
print(f"Cookie: {bytes(first_bytes[1:17]).hex()}")

# Position 17-20: kex_algorithms length
kex_len = struct.unpack('>I', bytes(first_bytes[17:21]))[0]
print(f"KEX alg length: {kex_len}")

# The kex_algorithms start at position 21
# Let's show the first 50 bytes of the string
kex_start = bytes(first_bytes[21:21+min(100, len(first_bytes)-21)])
print(f"KEX alg start: {kex_start}")

# Let's also check if there's more data after the first 50 bytes
# The test shows Remote KEXINIT bytes length: 1062
# So the full KEXINIT is 1062 bytes
# Let's parse more of it

# Actually, let me re-read the first 50 bytes more carefully
# The bytes are signed in Java, so negative values need to be converted
# -91 = 165, -64 = 192, etc.

# Let me verify the kex_algorithms length
# Position 17-20: [0, 0, 1, 3]
# This is 0x00000103 = 259 in decimal
print(f"\nKEX alg length bytes: {first_bytes[17:21]}")
print(f"KEX alg length (decimal): {kex_len}")

# If the kex_algorithms is 259 bytes, then the string should be 259 characters
# Let's check if the string starts correctly
kex_str = kex_start.decode('ascii', errors='replace')
print(f"KEX alg string (first 100 chars): {kex_str[:100]}")

# Check for kex-strict-s-v00
if 'kex-strict-s-v00' in kex_str:
    print("FOUND kex-strict-s-v00 in first 100 chars")
else:
    print("kex-strict-s-v00 NOT in first 100 chars")
    print("Need to read more bytes to find it")