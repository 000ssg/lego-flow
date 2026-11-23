#!/usr/bin/env python3
"""Capture and parse server KEXINIT from actual wire."""
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header
    while len(data) < pkt_len + 4:
        chunk = sock.recv(pkt_len + 4 - len(data))
        if not chunk:
            break
        data += chunk
    return data

# Connect and read version
s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
version = b''
while b'\n' not in version:
    version += s.recv(1)
print(f"Server version: {version.strip().decode()}")

# Send a minimal KEXINIT
my_kexinit = bytes([
    20,  # message type
    0, 0, 0, 16,  # kex_algorithms length = 16
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,  # dummy cookie
    0, 0, 0, 31,  # host_key_algorithms length = 31
    115, 115, 104, 45, 101, 100, 50, 53, 53, 49, 57, 44, 101, 99, 100, 115, 97, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 53, 50, 49,
    0, 0, 0, 52,  # encC2s length = 52
    97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
    0, 0, 0, 52,  # encS2c length = 52
    97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
    0, 0, 0, 43,  # macC2s length = 43
    104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54,
    0, 0, 0, 43,  # macS2c length = 43
    104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54,
    0, 0, 0, 4,  # compC2s length = 4
    110, 111, 110, 101,
    0, 0, 0, 4,  # compS2c length = 4
    110, 111, 110, 101,
    0, 0, 0, 0,  # langC2s length = 0
    0, 0, 0, 0,  # langS2c length = 0
    0,  # first_kex_follows = false
    0, 0, 0, 0,  # reserved
])

# Calculate padding
pkt_len = len(my_kexinit) - 4
pad_len = (8 - (1 + pkt_len) % 8) % 8
if pad_len < 4:
    pad_len += 8
full_packet = struct.pack('>I', len(my_kexinit)) + bytes([pad_len]) + my_kexinit + bytes(pad_len)
s.sendall(full_packet)
print(f"Sent KEXINIT, len={len(full_packet)}")

# Read server KEXINIT
pkt = read_packet(s)
if pkt:
    print(f"Server KEXINIT len={len(pkt)}")
    print(f"First 200 bytes hex: {pkt[:200].hex()}")
    
    # Parse it manually
    buf = pkt[4:]  # skip length field
    msg_type = buf[0]
    print(f"Message type: {msg_type}")
    
    cookie = buf[1:17]
    print(f"Cookie: {cookie.hex()}")
    
    pos = 17
    # Read kex_algorithms
    kex_len = struct.unpack('>I', buf[pos:pos+4])[0]
    pos += 4
    print(f"KEX alg length: {kex_len}")
    if 0 < kex_len < 500:
        kex_algs = buf[pos:pos+kex_len].decode('ascii', errors='replace')
        pos += kex_len
        print(f"KEX alg: {kex_algs}")
        print(f"Has kex-strict-s-v00: {'kex-strict-s-v00' in kex_algs}")
    else:
        print(f"Invalid kex_len={kex_len}")
        print(f"Raw bytes at pos {pos}: {buf[pos:pos+50].hex()}")
else:
    print("No response from server")

s.close()