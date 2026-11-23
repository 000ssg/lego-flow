#!/usr/bin/env python3
"""Capture and parse the actual KEXINIT from the OpenSSH server."""
import socket
import struct

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len_byte = sock.recv(1)
    if len(pad_len_byte) < 1:
        return None
    payload_len = pkt_len - 1 - (pad_len_byte[0] & 0xFF)
    payload = sock.recv(payload_len)
    if len(payload) < payload_len:
        return None
    return payload

def parse_name_list(data):
    """Parse a name list from SSH binary data."""
    length = struct.unpack('>I', data[:4])[0]
    name_list = data[4:4+length].decode('utf-8')
    return name_list.split(','), 4+length

# Connect to server
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))
sock.settimeout(5)

# Read banner
banner = b''
while b'\n' not in banner:
    banner += sock.recv(1)
print(f'Server banner: {banner.decode().strip()}')

# Read KEXINIT
kexinit = read_packet(sock)
if kexinit:
    print(f'KEXINIT length: {len(kexinit)}')
    print(f'KEXINIT first 50 bytes: {kexinit[:50]}')
    
    # Parse kex_algorithms
    kex_algs, kex_len = parse_name_list(kexinit[17:])
    print(f'KEX algorithms length: {kex_len}')
    print(f'KEX algorithms: {", ".join(kex_algs)}')
    print(f'kex-strict-s-v00 present: {"kex-strict-s-v00@openssh.com" in kex_algs}')
else:
    print('Failed to read KEXINIT')

sock.close()
