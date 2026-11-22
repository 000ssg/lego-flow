#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH client."""
import socket
import struct
import time

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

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

# Send KEXDH_INIT (non-strict, 78 bytes)
if not has_strict:
    # Standard non-strict KEXDH_INIT
    kexdh_init = bytes.fromhex('1e00000004000000000000004104' + 'aa' * 32)  # 32 bytes of dummy public key
    print(f'Sending KEXDH_INIT len={len(kexdh_init)}')
    s.send(kexdh_init)
    
    # Read KEXDH_REPLY
    pkt = read_packet(s)
    if pkt:
        print(f'Server KEXDH_REPLY len={len(pkt)}')
        msg_type = pkt[4]
        print(f'Message type: {msg_type}')
    else:
        print('No response from server')
else:
    print('Server supports strict KEX')

s.close()
