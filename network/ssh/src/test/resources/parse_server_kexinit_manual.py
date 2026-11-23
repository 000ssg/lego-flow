#!/usr/bin/env python3
"""Parse the server KEXINIT from test output."""
import struct

# From test: [CLIENT] Received KEXINIT: len=1062
# First 50 bytes: [20, -25, 74, 42, -40, -10, -98, -38, 53, 63, -105, -110, -38, -9, -73, 52, -59, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# We need to get the full KEXINIT bytes from the test output
# Let's parse what we have and estimate the rest

# First 50 bytes:
first_50 = bytes([20, 231, 74, 42, 216, 246, 158, 218, 53, 63, 151, 146, 218, 247, 183, 52, 201, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45])

print("First 50 bytes (hex):", first_50.hex())
print()

# Parse
pos = 0
msg_type = first_50[pos]
pos += 1
print(f"Message type: {msg_type}")

cookie = first_50[pos:pos+16]
pos += 16
print(f"Cookie: {cookie.hex()}")

# Parse kex_algorithms
kex_len = struct.unpack('>I', first_50[pos:pos+4])[0]
pos += 4
print(f"kex_algorithms length: {kex_len}")

# The kex_algorithms string is kex_len bytes, but we only have 50 - pos bytes
# Let's estimate what the full string would be
remaining_in_50 = len(first_50) - pos
print(f"Remaining bytes in first 50: {remaining_in_50}")
partial_str = first_50[pos:pos+remaining_in_50].decode('utf-8', errors='replace')
print(f"Partial kex_algorithms: {partial_str}")

# Expected: 230 bytes based on sshd -T
# Actual: 259 bytes
# Difference: 29 bytes

# Let's check what the extra 29 bytes might be
expected_str = "curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256"
print(f"\nExpected kex_algorithms ({len(expected_str)} bytes):")
print(f"  {expected_str}")

# Check if kex-strict is in the expected string
has_strict = 'kex-strict' in expected_str
print(f"\nkex-strict in expected: {has_strict}")

# The actual is 259 bytes, expected is 230 bytes
# Difference is 29 bytes
# What could be 29 bytes?
# kex-strict-s-v00@openssh.com is 29 bytes!
strict_alg = "kex-strict-s-v00@openssh.com"
print(f"\nkex-strict-s-v00@openssh.com length: {len(strict_alg)} bytes")

# So the server IS advertising kex-strict-s-v00@openssh.com
# But sshd -T shows it's NOT in the config
# This suggests the server is adding it automatically despite the config

# Let's verify by checking if 230 + 29 = 259
print(f"\n230 + 29 = {230 + 29} (expected 259)")
