#!/usr/bin/env python3
"""Parse SSH KEXINIT and check for strict KEX support."""
import socket
import struct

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
print('Server version:', data.decode('utf-8').strip())

# Read server KEXINIT
pkt = read_packet(s)
if pkt:
    print(f'Server KEXINIT: len={len(pkt)}, pkt_len={struct.unpack(">I", pkt[:4])[0]}')
    # Parse KEXINIT
    pos = 4  # skip packet length
    pos += 16  # skip cookies
    kex_algs = pkt[pos:pos+200].decode('ascii', errors='replace')
    print(f'KEX algorithms (first 200): {kex_algs}')
    
    # Check for strict KEX
    if b'kex-strict' in pkt:
        print('FOUND: Server supports strict KEX!')
    else:
        print('NOT FOUND: Server does NOT advertise strict KEX')
        
    # Find all algorithms
    pos = 4
    pos += 16  # cookies
    kex_len = struct.unpack('>I', pkt[pos:pos+4])[0]
    pos += 4
    kex_algs = pkt[pos:pos+kex_len].decode('ascii', errors='replace')
    print(f'KEX algorithms: {kex_algs}')
    
    if 'kex-strict-s-v00@openssh.com' in kex_algs:
        print('FOUND: kex-strict-s-v00@openssh.com')
    else:
        print('NOT FOUND: kex-strict-s-v00@openssh.com')

s.close()