#!/usr/bin/env python3
"""Capture and parse the actual KEXINIT from the OpenSSH server."""
import socket
import struct
import random

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len_byte = sock.recv(1)
    if len(pad_len_byte) < 1:
        return None
    pad_len = pad_len_byte[0] & 0xFF
    payload_len = pkt_len - 1 - pad_len
    payload = b''
    while len(payload) < payload_len:
        chunk = sock.recv(payload_len - len(payload))
        if not chunk:
            return None
        payload += chunk
    return payload

def write_packet(sock, payload):
    """Write SSH packet."""
    pad_len = (8 - (5 + len(payload)) % 8) % 8
    if pad_len < 4:
        pad_len += 8
    pkt_len = 1 + len(payload) + pad_len
    rand_bytes = bytes(random.randint(0, 255) for _ in range(pad_len))
    packet = struct.pack('>I', pkt_len) + bytes([pad_len]) + payload + rand_bytes
    sock.sendall(packet)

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

# Send a proper KEXINIT (matching standard SSH client format)
# First, let's just receive the server's KEXINIT without sending anything
# Actually, the server sends KEXINIT first, let's just read it
kexinit = read_packet(sock)
if kexinit:
    print(f'Server KEXINIT length: {len(kexinit)}')
    print(f'Server KEXINIT first 50 bytes: {list(kexinit[:50])}')
    
    # Parse kex_algorithms
    kex_algs, kex_len = parse_name_list(kexinit[17:])
    print(f'Server KEX algorithms length: {kex_len}')
    print(f'Server KEX algorithms: {", ".join(kex_algs)}')
    print(f'kex-strict-s-v00 present: {"kex-strict-s-v00@openssh.com" in kex_algs}')
else:
    print('Failed to read server KEXINIT')

sock.close()
