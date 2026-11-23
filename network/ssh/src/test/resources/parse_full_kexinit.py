#!/usr/bin/env python3
"""Parse the actual KEXINIT from test output to check for kex-strict."""
import struct

# From test: [CLIENT] Received KEXINIT: len=1062
# First 50 bytes: [20, 22, 33, 4, -37, 51, 98, 97, 75, -63, -122, -50, 92, -122, -83, 64, 42, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# Convert to unsigned
first_50 = [20, 22, 33, 4, -37, 51, 98, 97, 75, -63, -122, -50, 92, -122, -83, 64, 42, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]
first_50_u = [b & 0xFF for b in first_50]

print("=== Parsing KEXINIT ===")
print(f"Message type: {first_50_u[0]}")

# Cookie (16 bytes)
cookie = first_50_u[1:17]
print(f"Cookie: {bytes(cookie).hex()}")

# KEX algorithms length
kex_len = struct.unpack('>I', bytes(first_50_u[17:21]))[0]
print(f"KEX alg length: {kex_len}")

# KEX algorithms start
kex_start = bytes(first_50_u[21:])
print(f"KEX alg start (first 50 bytes): {kex_start.decode('ascii', errors='replace')}")

# Check if kex-strict-s-v00 is in the first 50 bytes
if b'kex-strict-s-v00' in kex_start:
    print("FOUND kex-strict-s-v00 in first 50 bytes")
else:
    print("kex-strict-s-v00 NOT in first 50 bytes")

# The full KEXINIT is 1062 bytes
# Let's calculate where kex-strict-s-v00 would be
# kex-strict-s-v00@openssh.com is 28 chars
# If it's at the end of the kex_algorithms list, it would be around position 21 + kex_len - 28

# Let's parse the full KEXINIT properly
# We need the full 1062 bytes, but we only have the first 50
# Let's estimate based on the length

print(f"\n=== Estimating full KEXINIT structure ===")
print(f"Total KEXINIT length: 1062 bytes")
print(f"Header (msg+cookie): 17 bytes")
print(f"KEX alg length field: 4 bytes")
print(f"KEX alg data: {kex_len} bytes")
print(f"Position after kex_algs: {17 + 4 + kex_len}")
print(f"Remaining: {1062 - (17 + 4 + kex_len)} bytes")

# Parse the rest
remaining = 1062 - (17 + 4 + kex_len)
print(f"\n=== Expected fields ===")
print(f"Host key algs: ~31 bytes")
print(f"Enc C2S: ~52 bytes")
print(f"Enc S2C: ~52 bytes")
print(f"MAC C2S: ~43 bytes")
print(f"MAC S2C: ~43 bytes")
print(f"Comp C2S: ~4 bytes")
print(f"Comp S2C: ~4 bytes")
print(f"Lang C2S: ~0 bytes")
print(f"Lang S2C: ~0 bytes")
print(f"First kex follows: 1 byte")
print(f"Reserved: 4 bytes")
print(f"Total estimated remaining: {31+52+52+43+43+4+4+0+0+1+4} bytes")

# The kex-strict-s-v00@openssh.com would be at the end of kex_algorithms
# Let's check if it's in the kex_algorithms string
kex_str = kex_start.decode('ascii', errors='replace')
print(f"\n=== KEX algorithms string (first 100 chars) ===")
print(f"{kex_str[:100]}")

# Check for kex-strict-s-v00
if 'kex-strict-s-v00' in kex_str:
    print("FOUND kex-strict-s-v00 in first 100 chars")
else:
    print("kex-strict-s-v00 NOT in first 100 chars")
    # It might be at the end of the kex_algorithms string
    # Let's estimate where it would be
    # kex-strict-s-v00@openssh.com is 28 chars
    # If kex_len is 259, and we've seen ~48 chars, there are ~211 chars remaining
    # kex-strict-s-v00@openssh.com would be at position 21 + 259 - 28 = 252
    print(f"\n=== Checking end of kex_algorithms ===")
    print(f"Estimated position of kex-strict-s-v00: {21 + kex_len - 28}")
    print(f"Last 50 chars of kex_algorithms would be at position: {21 + kex_len - 50}")