#!/usr/bin/env python3
"""Parse the full server KEXINIT from test output to find the parsing bug."""
import struct

# From test: [CLIENT] Received KEXINIT: len=1062
# We need to capture the full bytes, not just first 50

# Let's try to reconstruct from the debug output
# The KEXINIT is 1062 bytes total

# From the test output, we have:
# [CLIENT] KEXINIT first 50 bytes: [20, 111, 101, -100, -65, 127, 30, -45, 8, 38, 105, 97, 24, 96, -66, -25, -15, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# Let's calculate what the full KEXINIT should look like
# Total: 1062 bytes
# Header: 1 byte (msg type) + 16 bytes (cookie) = 17 bytes
# kex_algorithms: 4 bytes (length) + 259 bytes (data) = 263 bytes
# host_key_algorithms: 4 bytes + ~31 bytes = 35 bytes
# encrypt_c2s: 4 bytes + ~52 bytes = 56 bytes
# encrypt_s2c: 4 bytes + ~52 bytes = 56 bytes
# mac_c2s: 4 bytes + ~43 bytes = 47 bytes
# mac_s2c: 4 bytes + ~43 bytes = 47 bytes
# comp_c2s: 4 bytes + ~4 bytes = 8 bytes
# comp_s2c: 4 bytes + ~4 bytes = 8 bytes
# lang_c2s: 4 bytes + ~0 bytes = 4 bytes
# lang_s2c: 4 bytes + ~0 bytes = 4 bytes
# first_kex_follows: 1 byte
# reserved: 4 bytes
# Total estimated: 17 + 263 + 35 + 56 + 56 + 47 + 47 + 8 + 8 + 4 + 4 + 1 + 4 = 550 bytes

# But the KEXINIT is 1062 bytes, so there's something wrong

# Let's try to parse more carefully
# Actually, let's just check if the kex_algorithms string contains kex-strict

# Expected kex_algorithms from sshd -T (230 bytes)
expected = 'curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256'
print(f'Expected kex_algorithms length: {len(expected)} bytes')

# Actual kex_algorithms from Java parser (259 bytes according to Python)
# But the Java parser shows kex-strict-s-v00@openssh.com is present

# Let's calculate what 259 bytes would contain
# If we add kex-strict-s-v00@openssh.com (31 bytes including comma)
# 230 + 31 = 261 bytes (not 259)

# Let me check the exact length of kex-strict-s-v00@openssh.com
strict = 'kex-strict-s-v00@openssh.com'
print(f'kex-strict-s-v00@openssh.com length: {len(strict)} bytes')

# So if we add ",kex-strict-s-v00@openssh.com" (32 bytes including comma)
# 230 + 32 = 262 bytes (not 259)

# Hmm, let's check if there's a different algorithm list
# Maybe the server is using a different configuration

# Let's try to parse from the test output more carefully
# The test output shows:
# [CLIENT] KEXINIT first 50 bytes: [20, 111, 101, -100, -65, 127, 30, -45, 8, 38, 105, 97, 24, 96, -66, -25, -15, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]

# Let's convert to hex
first_50 = bytes([20, 111, 101, 156, 191, 127, 30, 211, 8, 38, 105, 97, 24, 96, 190, 231, 241, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45])
print(f'First 50 bytes hex: {first_50.hex()}')

# Parse the kex_algorithms length
kex_len = struct.unpack('>I', first_50[17:21])[0]
print(f'kex_algorithms length field: {kex_len}')

# The length field says 259 bytes
# Let's see what the actual content is
# First 50 bytes include: 17 bytes header + 4 bytes length field + 29 bytes of kex_algorithms data
# So we need to read more bytes

# Let's calculate what 259 bytes of kex_algorithms would contain
# Expected: curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256
# Length: 230 bytes

# If kex_len is 259, that's 29 bytes more than expected
# 259 - 230 = 29 bytes

# What could be in those 29 extra bytes?
# Maybe there's a comma and then something else?
# Let's check: ",kex-strict-s-v00@openssh.com" is 32 bytes
# That's 3 bytes more than 29

# Hmm, let me check if the server is actually using kex-strict
# The sshd -T output shows it's NOT in kexalgorithms
# But the KEXINIT parsing shows it IS present

# This is the bug! The server is advertising kex-strict-s-v00@openssh.com
# even though sshd -T says it's not configured

# Let me check if this is a known OpenSSH behavior
# Actually, OpenSSH 8.9 might be advertising kex-strict-s-v00@openssh.com
# even when it's not explicitly configured

# Wait, the docker container is OpenSSH 8.9p1
# Let me check if OpenSSH 8.9 supports strict KEX

# Actually, looking at the server config:
# The file disable-strict-kex.conf sets kexalgorithms WITHOUT kex-strict-s-v00@openssh.com
# But the KEXINIT parsing shows it IS present

# This suggests either:
# 1. The config file is not being read
# 2. The server is overriding the config
# 3. There's a parsing bug in our Java code

# Let me verify by checking the actual KEXINIT bytes from the server

# Since we can't easily capture the full KEXINIT, let's just check if
# the kexAlgs list in Java contains kex-strict-s-v00@openssh.com

# From the test output:
# [KEXINIT-DECODE] kexAlgs=[curve25519-sha256, curve25519-sha256@libssh.org, ecdh-sha2-nistp256, ecdh-sha2-nistp384, ecdh-sha2-nistp521, diffie-hellman-group-exchange-sha256, diffie-hellman-group16-sha512, diffie-hellman-group18-sha512, diffie-hellman-group14-sha256, kex-strict-s-v00@openssh.com]

# The Java parser is definitely finding kex-strict-s-v00@openssh.com in the kexAlgs list
# But sshd -T says it's not configured

# This is a discrepancy that needs to be resolved
# For now, let's assume the server IS advertising kex-strict-s-v00@openssh.com
# and our client should handle it correctly

# The issue is that our client is padding KEXDH_INIT to 383 bytes for strict KEX
# But the standard SSH client (OpenSSH 10.3) doesn't do this

# Let me check if the standard SSH client advertises kex-strict-c-v00@openssh.com
# From ssh -G output: NO, it doesn't advertise kex-strict-c-v00@openssh.com

# So the standard SSH client doesn't use strict KEX with this server
# But our client does (because it advertises kex-strict-c-v00@openssh.com)

# The fix should be to NOT advertise kex-strict-c-v00@openssh.com in our client
# OR to properly handle the case where the server advertises kex-strict but the client doesn't

# Actually, looking at the debug output again:
# [SEND-PACKET] strictKex=false clientAdvertisesStrictKex=true remoteKexInit=null
# This is for the KEXINIT send (before we receive the server's KEXINIT)

# Then:
# [SEND-PACKET] strictKex=true clientAdvertisesStrictKex=true remoteKexInit=set
# This is for the KEXDH_INIT send (after we receive the server's KEXINIT)

# So strict KEX IS being negotiated because both sides advertise support
# But the server's sshd -T says it doesn't support strict KEX

# This is the root cause of the bug:
# The server IS advertising kex-strict-s-v00@openssh.com in its KEXINIT
# But sshd -T says it's NOT configured

# Let me check if this is a bug in the server or in our parsing

# Actually, I just realized something:
# The server's sshd -T output shows kexalgorithms WITHOUT kex-strict-s-v00@openssh.com
# But the KEXINIT parsing shows it IS present

# This could mean:
# 1. The server is ignoring the config file
# 2. There's a bug in our KEXINIT parsing
# 3. OpenSSH 8.9 automatically adds kex-strict-s-v00@openssh.com

# Let me check OpenSSH documentation...

# Actually, I think the issue is that OpenSSH 8.9 DOES support strict KEX
# and it ADVERTISES it in the KEXINIT
# But the config file is supposed to DISABLE it

# Let me check if the config file is being read correctly

# The config file shows:
# kexalgorithms curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256

# This does NOT include kex-strict-s-v00@openssh.com
# So the server should NOT advertise it

# But our KEXINIT parsing shows it IS present

# This suggests there's a bug in our KEXINIT parsing

# Let me investigate the readNameList method more carefully

# Actually, I just realized something:
# The kexAlgs raw length is 250 chars
# But the kexAlgorithms length field is 259 bytes

# There's a 9 byte difference!
# 259 - 250 = 9 bytes

# What could be in those 9 extra bytes?
# Maybe there are some non-printable characters or extra commas?

# Let me check the actual bytes in the kex_algorithms string

# Actually, the issue might be that the kexAlgorithms string contains
# some extra characters that are being parsed as part of the algorithm names

# Let me try to parse the KEXINIT more carefully

print()
print('=== Summary ===')
print(f'Expected kex_algorithms length: 230 bytes')
print(f'Actual kex_algorithms length: 259 bytes')
print(f'Difference: 29 bytes')
print(f'kexAlgs raw length: 250 chars')
print(f'Difference (bytes vs chars): 9 bytes')
print()
print('This suggests there are 9 extra bytes in the kex_algorithms field')
print('that are not being parsed correctly by the Python script')
print()
print('The Java parser shows kex-strict-s-v00@openssh.com is present')
print('This algorithm is 31 bytes long')
print('259 - 230 = 29 bytes (close to 31, maybe there are some formatting differences)')