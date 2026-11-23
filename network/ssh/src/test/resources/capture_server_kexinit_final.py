#!/usr/bin/env python3
"""Capture and parse the server KEXINIT from the actual SSH connection."""
import socket
import struct
import random
import os

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len = ord(sock.recv(1))
    total = pkt_len + 1
    payload = b''
    while len(payload) < total:
        data = sock.recv(total - len(payload))
        if not data:
            return None
        payload += data
    return payload

def parse_name_list(data, pos):
    """Parse a name list string."""
    name_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    name_str = data[pos:pos+name_len].decode('utf-8')
    pos += name_len
    names = name_str.split(',')
    return names, pos

# Connect and capture
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))

# Read server version
version_c = sock.recv(256).decode('utf-8', errors='replace').strip()
print(f"Server version: {version_c}")

# Send our version
sock.sendall(b"SSH-2.0-LegoFlow-Test\r\n")

# Read server KEXINIT (sent immediately after version exchange)
kexinit = read_packet(sock)
if kexinit:
    print(f"\nKEXINIT received: {len(kexinit)} bytes")
    print(f"KEXINIT hex: {kexinit.hex()}")
    
    # Parse KEXINIT
    pos = 0
    msg_type = kexinit[pos]
    pos += 1
    print(f"Message type: {msg_type} (expected 20 for KEXINIT)")
    
    cookie = kexinit[pos:pos+16]
    pos += 16
    print(f"Cookie: {cookie.hex()}")
    
    kex_algs, pos = parse_name_list(kexinit, pos)
    print(f"\nkex_algorithms ({len(kex_algs)} entries):")
    for alg in kex_algs:
        print(f"  - {alg}")
    
    # Check for kex-strict
    has_strict = any('kex-strict' in alg for alg in kex_algs)
    print(f"\nkex-strict-s-v00 present: {has_strict}")
    
    # Calculate expected length
    expected_len = 1 + 16  # msg + cookie
    for alg in kex_algs:
        expected_len += 4 + len(alg.encode('utf-8'))
    print(f"\nExpected kex_algorithms length: {expected_len - 1 - 16} bytes")
    print(f"Actual data remaining: {len(kexinit) - pos} bytes")
else:
    print("No KEXINIT received")

sock.close()
