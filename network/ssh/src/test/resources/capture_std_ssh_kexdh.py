#!/usr/bin/env python3
"""Capture KEXDH_INIT from standard SSH client using raw socket."""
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
    pad_len = sock.recv(1)
    if len(pad_len) < 1:
        return None
    pad_len = pad_len[0]
    payload = b''
    while len(payload) < pkt_len:
        data = sock.recv(pkt_len - len(payload))
        if not data:
            return None
        payload += data
    return payload

def parse_kexdh_init(data):
    """Parse KEXDH_INIT message."""
    pos = 0
    msg_type = data[pos]
    pos += 1
    
    # reserved (string)
    reserved_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    reserved = data[pos:pos+reserved_len]
    pos += reserved_len
    
    # client_pub_key (string)
    key_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    client_pub_key = data[pos:pos+key_len]
    
    return {
        'msg_type': msg_type,
        'reserved_len': reserved_len,
        'reserved_hex': reserved.hex(),
        'key_len': key_len,
        'key_hex': client_pub_key.hex(),
        'total_len': len(data)
    }

print("=" * 60)
print("Capturing KEXDH_INIT from standard SSH client...")
print("=" * 60)

# Connect to server and capture
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))
sock.settimeout(10)

# Read server version
version = b''
while True:
    b = sock.recv(1)
    if not b or b == b'\n':
        break
    version += b
print(f"Server version: {version.decode()}")

# Send client version
sock.sendall(b'SSH-2.0-LegoFlow-Test\r\n')

# Read server KEXINIT
kexinit = read_packet(sock)
if kexinit:
    print(f"Server KEXINIT: {len(kexinit)} bytes, type={kexinit[0]}")
    
    # Parse kex_algorithms
    pos = 17  # skip msg_type + cookie
    kex_len = struct.unpack('>I', kexinit[pos:pos+4])[0]
    pos += 4
    kex_algs = kexinit[pos:pos+kex_len].decode('utf-8', errors='replace')
    print(f"Server kex_algorithms length: {kex_len}")
    print(f"Server kex_algorithms: {kex_algs[:100]}...")
    print(f"kex-strict-s present: {'kex-strict-s' in kex_algs}")
else:
    print("No KEXINIT received")
    sock.close()
    exit(1)

# Send our KEXINIT (same as LegoFlow)
cookie = os.urandom(16)
kex_algs = b'ecdh-sha2-nistp256,curve25519-sha256'
# Build minimal KEXINIT
buf = bytearray()
buf.append(20)  # MSG_KEXINIT
buf.extend(cookie)
buf.extend(struct.pack('>I', len(kex_algs)))
buf.extend(kex_algs)
# Add empty lists for other fields
for _ in range(9):
    buf.extend(struct.pack('>I', 0))
buf.append(0)  # first_kex_packet_follows
buf.extend(struct.pack('>I', 0))  # reserved
kexinit_out = bytes(buf)

# Send packet
pkt_len = len(kexinit_out)
pad_len = (8 - ((1 + pkt_len) % 8)) % 8
if pad_len < 4:
    pad_len += 8
total = 1 + pkt_len + pad_len
packet = struct.pack('>I', total) + struct.pack('B', pad_len) + kexinit_out
sock.sendall(packet)

print(f"Sent KEXINIT: {len(kexinit_out)} bytes")

# Read KEXDH_INIT from server (it should send this if we're the server)
# But we're the client, so we need to send KEXDH_INIT
# Let me re-think this...

# Actually, let's just capture what the standard SSH client sends
sock.close()

print("\n" + "=" * 60)
print("Now running standard SSH client and capturing...")
print("=" * 60)
