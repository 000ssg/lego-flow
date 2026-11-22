#!/usr/bin/env python3
"""Capture SSH traffic using tcpdump and compare."""
import subprocess
import time
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

# Start tcpdump
proc = subprocess.Popen(
    ['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_test.pcap', 'port 2222'],
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE
)
time.sleep(0.5)

# Connect and exchange KEX
s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print(f'Server version: {data.decode().strip()}')

# Send KEXINIT
kexinit = bytes.fromhex('141e2b85489535630ae8d12578b500000103637572766532353531392d7368613235362c637572766532353531392d736861323536406c69627373682e6f72672c656364682d736861322d6e697374703235362c656364682d736861322d6e697374703338342c656364682d736861322d6e697374703532312c6469666669652d68656c6c6d616e2d67726f75702d65786368616e67652d7368613235362c6469666669652d68656c6c6d616e2d67726f757031362d7368613531322c6469666669652d68656c6c6d616e2d67726f757031382d7368613531322c6469666669652d68656c6c6d616e2d67726f757031342d736861323536')
s.send(kexinit)

# Read server KEXINIT
pkt = read_packet(s)
print(f'Server KEXINIT len={len(pkt)}')

# Parse server KEXINIT
buf = struct.unpack('>I', pkt[:4])[0]
pos = 4
cookie = pkt[pos:pos+16]
pos += 16
kex_len = struct.unpack('>I', pkt[pos:pos+4])[0]
pos += 4
kex_algs = pkt[pos:pos+kex_len].decode()
print(f'KEX algs: {kex_algs}')

# Check for kex-strict
has_strict = 'kex-strict-s-v00@openssh.com' in kex_algs
print(f'Has kex-strict: {has_strict}')

# Send KEXDH_INIT
kexdh_init = bytes.fromhex('1e00000004000000000000004104' + 'aa' * 32)
print(f'Sending KEXDH_INIT len={len(kexdh_init)}')
s.send(kexdh_init)

# Read response
pkt = read_packet(s)
if pkt:
    print(f'Server response len={len(pkt)}')
    msg_type = pkt[4]
    print(f'Message type: {msg_type}')
else:
    print('No response from server')

s.close()

# Stop tcpdump
proc.terminate()
proc.wait()

# Parse pcap
print()
print('=== Captured packets ===')
result = subprocess.run(
    ['tcpdump', '-r', '/tmp/ssh_test.pcap', '-X'],
    capture_output=True,
    text=True
)
print(result.stdout[:3000])
