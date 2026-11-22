#!/usr/bin/env python3
"""Parse SSH KEXINIT packet."""
import socket
import struct

s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print('Server version:', data.decode().strip())

# Send client version
s.sendall(b'SSH-2.0-LegoFlow-1.0\n')

# Read server KEXINIT
header = s.recv(4)
pkt_len = struct.unpack('>I', header)[0]
kexinit = header + s.recv(pkt_len)
print(f'Server KEXINIT: {len(kexinit)} bytes, pkt_len={pkt_len}')

# Parse KEXINIT
pos = 4  # skip packet length
msg_type = kexinit[pos]
pos += 1
print(f'Message type: {msg_type} (20=KEXINIT)')

pad_len = kexinit[pos]
pos += pad_len + 1
print(f'Padding: {pad_len} bytes')

# Parse algorithms
def read_string(data, pos):
    length = struct.unpack('>I', data[pos:pos+4])[0]
    return data[pos+4:pos+4+length], pos+4+length

kex_algs, pos = read_string(kexinit, pos)
print(f'KEX algorithms: {kex_algs.decode()}')

hostkey_algs, pos = read_string(kexinit, pos)
print(f'Host key algorithms: {hostkey_algs.decode()}')

c2s_cipher, pos = read_string(kexinit, pos)
print(f'Client->Server cipher: {c2s_cipher.decode()}')

s2c_cipher, pos = read_string(kexinit, pos)
print(f'Server->Client cipher: {s2c_cipher.decode()}')

# Check for kex-strict-s-v00
if b'kex-strict-s-v00@openssh.com' in kexinit:
    print('Server supports kex-strict-s-v00@openssh.com')
else:
    print('Server does NOT support kex-strict-s-v00@openssh.com')
