#!/usr/bin/env python3
"""Capture and compare SSH packets from LegoFlow vs standard SSH."""
import socket
import struct
import subprocess
import time
import os

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len = ord(sock.recv(1))
    payload_len = pkt_len - pad_len - 1
    payload = b''
    while len(payload) < payload_len:
        chunk = sock.recv(payload_len - len(payload))
        if not chunk:
            break
        payload += chunk
    padding = b''
    if pad_len > 0:
        padding = os.read(sock.fileno(), pad_len)
    return payload

def send_packet(sock, payload):
    """Send SSH packet."""
    pkt_len = len(payload) + 1  # +1 for padding length byte
    pad_len = (8 - (pkt_len % 8)) % 8
    if pad_len < 4:
        pad_len += 8
    pkt_len += pad_len
    packet = struct.pack('>I', pkt_len)
    packet += bytes([pad_len])
    packet += payload
    packet += os.urandom(pad_len)
    sock.sendall(packet)

def parse_kexinit(data):
    """Parse KEXINIT message."""
    pos = 1  # skip msg type
    cookie = data[pos:pos+16]
    pos += 16

    def read_name_list():
        nonlocal pos
        length = struct.unpack('>I', data[pos:pos+4])[0]
        pos += 4
        names = data[pos:pos+length].decode('utf-8')
        pos += length
        return names.split(',')

    return {
        'kex_algs': read_name_list(),
        'host_key_algs': read_name_list(),
        'enc_c2s': read_name_list(),
        'enc_s2c': read_name_list(),
        'mac_c2s': read_name_list(),
        'mac_s2c': read_name_list(),
    }

# Capture standard SSH client packets
print("=== Capturing standard SSH client ===")
# We can't easily intercept the standard SSH client, so let's just parse our client's packets
print("Note: Cannot easily capture standard SSH client packets")
print("")

# Now let's parse our client's KEXINIT from test output
print("=== Our client KEXINIT (from test) ===")
# From test: Local KEXINIT bytes: [20, -80, -115, -2, 42, -23, 10, 15, 61, -34, 41, 92, -97, -81, -111, -55, -27, 0, 0, 0, 47, ...]
lf_kexinit = bytes([20, -80, -115, -2, 42, -23, 10, 15, 61, -34, 41, 92, -97, -81, -111, -55, -27, 0, 0, 0, 47, 101, 99, 100, 104, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 101, 120, 116, 45, 105, 110, 102, 111, 45, 99, 0, 0, 0, 31, 115, 115, 104, 45, 101, 100, 50, 53, 53, 49, 57, 44, 101, 99, 100, 115, 97, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 53, 50, 49, 0, 0, 0, 52, 97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 0, 0, 0, 52, 97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 0, 0, 0, 43, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 0, 0, 0, 43, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 0, 0, 0, 4, 110, 111, 110, 101, 0, 0, 0, 4, 110, 111, 110, 101, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])
parsed = parse_kexinit(lf_kexinit)
print(f"kex_algs: {parsed['kex_algs']}")
print(f"host_key_algs: {parsed['host_key_algs']}")
print(f"enc_c2s: {parsed['enc_c2s']}")
print(f"mac_c2s: {parsed['mac_c2s']}")
print(f"Total KEXINIT length: {len(lf_kexinit)} bytes")