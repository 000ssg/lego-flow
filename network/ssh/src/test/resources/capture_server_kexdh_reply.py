#!/usr/bin/env python3
"""Capture KEXDH_INIT from standard SSH client."""
import socket
import struct
import sys

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    length = struct.unpack('>I', header)[0]
    packet_type = ord(sock.recv(1))
    payload = sock.recv(length - 1)
    return packet_type, payload

# Connect to server
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.settimeout(5)
sock.connect(('localhost', 2222))

# Read version
version = b''
while b'\n' not in version:
    version += sock.recv(1)
print(f"Server version: {version.strip()}")

# Send our version
sock.send(b'SSH-2.0-test\n')

# Read server KEXINIT
pkt = read_packet(sock)
if pkt:
    msg_type, payload = pkt
    print(f"Server KEXINIT type: {msg_type}")

    # Send our KEXINIT
    our_kexinit = b'\x14' + b'\x00' * 16 + b'\x00\x00\x00\x01\x1e' + b'\x00' * 300
    sock.send(struct.pack('>I', len(our_kexinit) + 1) + bytes([len(our_kexinit)]) + our_kexinit)

    # Read server KEXDH_REPLY
    pkt = read_packet(sock)
    if pkt:
        msg_type, payload = pkt
        print(f"Server KEXDH_REPLY type: {msg_type}")
        print(f"Server KEXDH_REPLY hex: {payload.hex()}")

sock.close()