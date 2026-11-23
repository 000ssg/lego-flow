#!/usr/bin/env python3
"""Capture and compare KEXINIT from standard SSH vs LegoFlow."""
import socket
import struct
import subprocess
import time
import os

def read_packet(sock):
    """Read SSH packet with proper length prefix."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    if pkt_len == 0:
        return None
    data = sock.recv(pkt_len)
    while len(data) < pkt_len:
        chunk = sock.recv(pkt_len - len(data))
        if not chunk:
            return None
        data += chunk
    return data

def parse_kexinit(data):
    """Parse KEXINIT to extract kex_algorithms."""
    if data[0] != 20:
        return None
    # Skip cookie (16 bytes)
    pos = 17
    # Read kex_algorithms
    kex_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    kex_str = data[pos:pos+kex_len].decode('utf-8', errors='replace')
    return kex_str

# Connect to server
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.settimeout(5)
sock.connect(('localhost', 2222))

# Read banner
banner = b''
while b'\r\n' not in banner:
    chunk = sock.recv(1)
    if not chunk:
        break
    banner += chunk
print(f"Server banner: {banner.decode().strip()}")

# Send our KEXINIT
kexinit = bytes([
    20,  # message type
    # 16 bytes of random cookie
    0x00] * 16 +
    # kex_algorithms (same as LegoFlow)
    struct.pack('>I', 76) +
    b'ecdh-sha2-nistp256,curve25519-sha256,ext-info-c,kex-strict-c-v00@openssh.com' +
    # host key algorithms
    struct.pack('>I', 23) +
    b'ssh-ed25519,ecdsa-sha2-nistp521' +
    # enc_c2s
    struct.pack('>I', 52) +
    b'aes128-gcm@openssh.com,chacha20-poly1305@openssh.com' +
    # enc_s2c
    struct.pack('>I', 52) +
    b'aes128-gcm@openssh.com,chacha20-poly1305@openssh.com' +
    # mac_c2s
    struct.pack('>I', 43) +
    b'hmac-sha2-256-etm@openssh.com,hmac-sha2-256' +
    # mac_s2c
    struct.pack('>I', 43) +
    b'hmac-sha2-256-etm@openssh.com,hmac-sha2-256' +
    # comp_c2s
    struct.pack('>I', 4) +
    b'none' +
    # comp_s2c
    struct.pack('>I', 4) +
    b'none' +
    # lang_c2s
    struct.pack('>I', 0) +
    # lang_s2c
    struct.pack('>I', 0) +
    # first_kex_packet_follows
    struct.pack('>I', 0) +
    struct.pack('>I', 0)  # reserved
)

# Send KEXINIT
sock.sendall(struct.pack('>I', len(kexinit)) + kexinit)
print(f"Sent KEXINIT: {len(kexinit)} bytes")

# Try to read response
try:
    sock.settimeout(2)
    response = read_packet(sock)
    if response:
        print(f"Response: type={response[0]} len={len(response)}")
        if response[0] == 108:  # DISCONNECT
            err_code = struct.unpack('>I', response[1:5])[0]
            msg_len = struct.unpack('>I', response[5:9])[0]
            msg = response[9:9+msg_len].decode('utf-8', errors='replace')
            print(f"DISCONNECT: code={err_code} msg={msg}")
    else:
        print("No response (timeout or closed)")
except socket.timeout:
    print("Timeout waiting for response")
except Exception as e:
    print(f"Error: {e}")

sock.close()
