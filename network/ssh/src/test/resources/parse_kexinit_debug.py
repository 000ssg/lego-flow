#!/usr/bin/env python3
"""Parse KEXINIT from test output."""

# From test output:
# [CLIENT] Received KEXINIT: len=1062
# [CLIENT] KEXINIT first 50 bytes: [20, 38, -115, 77, -39, 69, 7, 71, 66, 4, -71, 105, 25, 35, -41, -92, -60, 0, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 56, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57]

first_bytes = [20, 38, -115, 77, -39, 69, 7, 71, 66, 4, -71, 105, 25, 35, -41, -92, -60, 0, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 56, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57]

# Convert to bytes
import struct
data = bytes([b & 0xFF for b in first_bytes])
print(f'First 50 bytes hex: {data.hex()}')
print()

# Parse KEXINIT
pos = 0
msg_type = data[pos]
pos += 1
print(f'Message type: {msg_type}')

cookie = data[pos:pos+16]
pos += 16
print(f'Cookie: {cookie.hex()}')

kex_len = struct.unpack('>I', data[pos:pos+4])[0]
pos += 4
print(f'KEX algorithms length: {kex_len}')

kex_algs = data[pos:pos+kex_len]
pos += kex_len
print(f'KEX algorithms: {kex_algs.decode("ascii", errors="replace")}')
print()

# Check for kex-strict
if b'kex-strict-s-v00@openssh.com' in kex_algs:
    print('FOUND kex-strict-s-v00@openssh.com')
else:
    print('NOT FOUND kex-strict-s-v00@openssh.com')

# Print remaining bytes
print(f'\nRemaining bytes after kex-algorithms: {len(data) - pos}')
if pos < len(data):
    print(f'Next field: {data[pos:pos+20].hex()}')
    next_len = struct.unpack('>I', data[pos:pos+4])[0]
    print(f'Next field length: {next_len}')
