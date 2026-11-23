#!/usr/bin/env python3
"""Capture and parse KEXINIT from standard SSH client."""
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

def parse_kexinit(data):
    """Parse a KEXINIT message."""
    pos = 0
    msg_type = data[pos]
    pos += 1
    cookie = data[pos:pos+16]
    pos += 16
    print(f"Cookie: {cookie.hex()}")

    def read_name_list():
        nonlocal pos
        length = struct.unpack('>I', data[pos:pos+4])[0]
        pos += 4
        names = data[pos:pos+length].decode('ascii')
        pos += length
        return names

    kex_algs = read_name_list()
    print(f"kex_algorithms: {kex_algs}")
    print(f"kex_algorithms length: {len(kex_algs)}")

    hostkey_algs = read_name_list()
    print(f"hostkey_algorithms: {hostkey_algs}")

    c2s_cipher = read_name_list()
    print(f"client_to_server_ciphers: {c2s_cipher}")

    s2c_cipher = read_name_list()
    print(f"server_to_client_ciphers: {s2c_cipher}")

    c2s_mac = read_name_list()
    print(f"client_to_server_macs: {c2s_mac}")

    s2c_mac = read_name_list()
    print(f"server_to_client_macs: {s2c_mac}")

    c2s_comp = read_name_list()
    print(f"client_to_server_compression: {c2s_comp}")

    s2c_comp = read_name_list()
    print(f"server_to_client_compression: {s2c_comp}")

    c2s_lang = read_name_list()
    print(f"client_to_server_languages: {c2s_lang}")

    s2c_lang = read_name_list()
    print(f"server_to_client_languages: {s2c_lang}")

    first_kex = data[pos]
    print(f"first_kex_packet_follows: {first_kex}")

    return data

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
sock.send(b'SSH-2.0-python-test\n')

# Read server KEXINIT
pkt = read_packet(sock)
if pkt:
    msg_type, payload = pkt
    print(f"Server KEXINIT type: {msg_type}")
    print(f"Server KEXINIT payload length: {len(payload)}")
    print(f"Server KEXINIT hex: {payload.hex()}")
    parse_kexinit(payload)

sock.close()