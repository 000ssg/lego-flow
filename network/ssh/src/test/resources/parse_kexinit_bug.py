#!/usr/bin/env python3
"""Parse the KEXINIT from test output to find the parsing bug."""
import struct

# From test: [CLIENT] Received KEXINIT: len=1062
# First 50 bytes: [20, 47, 115, -71, 125, 86, 121, -24, -52, -103, -25, -94, 117, 125, 14, -84, -58, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]
first_50 = [20, 47, 115, 185, 86, 121, 232, 100, 204, 153, 231, 162, 117, 125, 14, 172, 198, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# Parse kex_algorithms length
kex_len = struct.unpack('>I', bytes(first_50[17:21]))[0]
print(f'KEX alg length from bytes: {kex_len}')

# Parse the kex_algorithms string
kex_str = ''.join(chr(b) if 32 <= b < 127 else '.' for b in first_50[21:50])
print(f'KEX alg start (first 29 bytes): {kex_str}')

# The server's actual kexalgorithms from sshd -T is 230 bytes
# But we're reading 259 bytes
# Difference: 29 bytes

# Let's check if kex-strict-s-v00@openssh.com is in the full string
# It's 28 bytes: kex-strict-s-v00@openssh.com
# Plus comma: 1 byte
# Total: 29 bytes

# So the server's kexalgorithms is:
# curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256
# Length: 230 bytes

# But we're reading 259 bytes, which includes kex-strict-s-v00@openssh.com
# This means the KEXINIT is actually 29 bytes longer than expected

# Let me check if there's a parsing bug in readNameList
print()
print('Expected kex_algorithms length: 230')
print(f'Actual kex_algorithms length: {kex_len}')
print(f'Difference: {kex_len - 230} bytes')
print()
print('kex-strict-s-v00@openssh.com length: 28')
print('Comma + kex-strict-s-v00@openssh.com: 29')
print('Total extra: 29 bytes')