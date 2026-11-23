#!/usr/bin/env python3
"""Parse the server KEXINIT from test output to find the parsing bug."""
import struct

# From test: [CLIENT] Received KEXINIT: len=1062
# First 50 bytes: [20, 111, 101, -100, -65, 127, 30, -45, 8, 38, 105, 97, 24, 96, -66, -25, -15, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# Convert to bytes (handle negative values)
first_50 = bytes([20, 111, 101, 156, 191, 127, 30, 211, 8, 38, 105, 97, 24, 96, 190, 231, 241, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45])
print(f'First 50 bytes: {first_50.hex()}')

# Parse cookie (16 bytes after message type)
cookie = first_50[1:17]
print(f'Cookie: {cookie.hex()}')

# Parse kex_algorithms (starts at offset 17)
kex_len = struct.unpack('>I', first_50[17:21])[0]
print(f'kex_algorithms length: {kex_len}')
kex_algs = first_50[21:21+kex_len].decode('utf-8', errors='replace')
print(f'kex_algorithms: {kex_algs}')
print(f'kex-strict-s-v00 present: {"kex-strict-s-v00@openssh.com" in kex_algs}')

# Expected kex_algorithms from sshd -T
expected = 'curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256'
print(f'Expected length: {len(expected)}')
print(f'Difference: {kex_len - len(expected)} bytes')

# What's in the extra bytes?
if kex_len > len(expected):
    extra = kex_algs[len(expected):]
    print(f'Extra bytes: {repr(extra)}')
    print(f'Extra bytes hex: {extra.encode().hex()}')