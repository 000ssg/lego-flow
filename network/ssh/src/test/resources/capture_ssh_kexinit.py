#!/usr/bin/env python3
"""Capture and compare KEXINIT from standard SSH vs LegoFlow."""
import subprocess
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

def parse_kexinit(pkt):
    """Parse KEXINIT packet and return kex algorithms."""
    buf = pkt[4:]  # Skip 4-byte length prefix
    pos = 0
    msg_type = buf[pos]
    pos += 1
    
    cookie = buf[pos:pos+16]
    pos += 16
    
    kex_len = struct.unpack('>I', buf[pos:pos+4])[0]
    pos += 4
    kex_algs = buf[pos:pos+kex_len].decode()
    
    return kex_algs

# Capture standard SSH client KEXINIT
print('=== Standard SSH Client ===')
result = subprocess.run(
    ['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_std.pcap', 'port 2222', '-c', '10'],
    capture_output=True
)

# Run SSH client
ssh_proc = subprocess.Popen(
    ['ssh', '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', '-p', '2222', 'legoflow@localhost', 'echo', 'test'],
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE
)

import time
time.sleep(1)
ssh_proc.terminate()

# Read pcap
result = subprocess.run(
    ['tcpdump', '-r', '/tmp/ssh_std.pcap', '-X'],
    capture_output=True,
    text=True
)
print(result.stdout[:2000])

# Parse with Python
print()
print('=== Python parse of server KEXINIT ===')
s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print(f'Server version: {data.decode().strip()}')

# Send simple KEXINIT
kexinit = bytes([20]) + bytes(16) + struct.pack('>I', 0) + bytes(1042)
s.send(kexinit)

# Read server KEXINIT
pkt = read_packet(s)
if pkt:
    kex_algs = parse_kexinit(pkt)
    print(f'Server KEXINIT len={len(pkt)}')
    print(f'KEX algorithms: {kex_algs[:200]}...')
    print(f'Has kex-strict-s-v00: {"kex-strict-s-v00@openssh.com" in kex_algs}')
else:
    print('No response')

s.close()
