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

# Send our KEXINIT
my_kexinit = bytes([
    20,  # message type
    0, 0, 0, 16,  # kex_algorithms length = 16
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,  # dummy cookie
    0, 0, 0, 0,  # host_key_algorithms length = 0
    0, 0, 0, 0,  # encC2s length = 0
    0, 0, 0, 0,  # encS2c length = 0
    0, 0, 0, 0,  # macC2s length = 0
    0, 0, 0, 0,  # macS2c length = 0
    0, 0, 0, 1,  # compC2s length = 1, value = "none"
    110, 111, 110, 101,
    0, 0, 0, 1,  # compS2c length = 1, value = "none"
    110, 111, 110, 101,
    0, 0, 0, 0,  # langC2s length = 0
    0, 0, 0, 0,  # langS2c length = 0
    0,  # first_kex_follows = false
    0, 0, 0, 0,  # reserved
])

# Calculate padding to make packet length a multiple of 8
pkt_len = len(my_kexinit) - 4  # exclude the length field itself
pad_len = (8 - (1 + pkt_len) % 8) % 8
if pad_len < 4:
    pad_len += 8
full_packet = struct.pack('>I', len(my_kexinit)) + bytes([pad_len]) + my_kexinit + bytes(pad_len)
s.sendall(full_packet)
print(f"Sent KEXINIT, len={len(full_packet)}")

# Read server response
pkt = read_packet(s)
if pkt:
    print(f"Server KEXINIT len={len(pkt)}")
    print(f"First 100 bytes hex: {pkt[:100].hex()}")
    
    # Parse it
    buf = pkt[4:]  # skip length field
    msg_type = buf[0]
    print(f"Message type: {msg_type}")
    
    cookie = buf[1:17]
    print(f"Cookie: {cookie.hex()}")
    
    # Read kex_algorithms
    kex_len = struct.unpack('>I', buf[17:21])[0]
    print(f"KEX alg length: {kex_len}")
    if kex_len > 0 and kex_len < 500:
        kex_algs = buf[21:21+kex_len].decode('ascii', errors='replace')
        print(f"KEX alg: {kex_algs[:100]}...")
        print(f"Has kex-strict: {'kex-strict-s-v00' in kex_algs}")
    else:
        print(f"Invalid kex_len={kex_len}, showing raw bytes: {buf[21:50].hex()}")
else:
    print("No response from server")

s.close()