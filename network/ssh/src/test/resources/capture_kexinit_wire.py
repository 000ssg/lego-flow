#!/usr/bin/env python3
"""Parse KEXINIT from tcpdump capture."""
import subprocess
import struct

# Run tcpdump capture
result = subprocess.run(
    ['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_kexinit2.pcap', 'port 2222'],
    capture_output=True,
    text=True
)
print(f'tcpdump started: {result.stdout}')

import time
import socket

# Connect and capture
s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print('Server version:', data.decode('utf-8').strip())

# Read server KEXINIT
header = s.recv(4)
if len(header) < 4:
    print('Failed to read KEXINIT header')
    s.close()
    exit(1)

pkt_len = struct.unpack('>I', header)[0]
print(f'Packet length: {pkt_len}')

kexinit = header + s.recv(pkt_len)
print(f'Total KEXINIT bytes: {len(kexinit)}')
print(f'First 50 bytes hex: {kexinit[:50].hex()}')
print()

# Parse KEXINIT
pos = 0
msg_type = kexinit[pos]
pos += 1
print(f'Message type: {msg_type}')

cookie = kexinit[pos:pos+16]
pos += 16
print(f'Cookie: {cookie.hex()}')

kex_len = struct.unpack('>I', kexinit[pos:pos+4])[0]
pos += 4
print(f'KEX algorithms length: {kex_len}')

kex_algs = kexinit[pos:pos+kex_len]
pos += kex_len
print(f'KEX algorithms: {kex_algs.decode("ascii", errors="replace")}')
print()

# Check for kex-strict
if b'kex-strict-s-v00@openssh.com' in kex_algs:
    print('FOUND kex-strict-s-v00@openssh.com')
else:
    print('NOT FOUND kex-strict-s-v00@openssh.com')

s.close()

import os
os.system('kill $(lsof -t /tmp/ssh_kexinit2.pcap) 2>/dev/null')