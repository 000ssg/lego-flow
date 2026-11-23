#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH client."""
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

# Send KEXINIT
my_kexinit = bytes([
    20,  # message type
    0, 0, 0, 16,  # kex_algorithms length = 16
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,  # dummy cookie
    0, 0, 0, 31,  # host_key_algorithms length = 31
    115, 115, 104, 45, 101, 100, 50, 53, 53, 49, 57, 44, 101, 99, 100, 115, 97, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 53, 50, 49,
    0, 0, 0, 52,  # encC2s length = 52
    97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
    0, 0, 0, 52,  # encS2c length = 52
    97, 101, 115, 49, 50, 58, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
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
    
    # Parse kex_algorithms
    buf = pkt[4:]
    kex_len = struct.unpack('>I', buf[17:21])[0]
    print(f"KEX alg length: {kex_len}")
    if kex_len > 0 and kex_len < 500:
        kex_algs = buf[21:21+kex_len].decode('ascii', errors='replace')
        print(f"KEX alg: {kex_algs}")
        print(f"Has kex-strict-s-v00: {'kex-strict-s-v00' in kex_algs}")
        
        # Now send KEXDH_INIT with curve25519
        # For curve25519, we need a 32-byte public key
        import os
        q_c = bytes([0x40] + os.urandom(32))  # 33 bytes (32 bytes + 0x40 prefix)
        
        kexdh_init = bytes([
            30,  # message type
            0, 0, 0, 4,  # reserved length = 4
            0, 0, 0, 0,  # reserved content
            0, 0, 0, len(q_c),  # Q_C length
        ]) + q_c
        
        print(f"KEXDH_INIT payload len={len(kexdh_init)}")
        print(f"KEXDH_INIT hex: {kexdh_init.hex()}")
        
        # Pad to 383 bytes for strict KEX
        if len(kexdh_init) < 383:
            kexdh_init += os.urandom(383 - len(kexdh_init))
        
        pkt_len = len(kexdh_init) - 4
        pad_len = (8 - (1 + pkt_len) % 8) % 8
        full_packet = struct.pack('>I', len(kexdh_init)) + bytes([pad_len]) + kexdh_init + bytes(pad_len)
        s.sendall(full_packet)
        print(f"Sent KEXDH_INIT, len={len(full_packet)}")
        
        # Read response
        pkt = read_packet(s)
        if pkt:
            print(f"Response len={len(pkt)}")
            print(f"Message type: {pkt[4]}")
            print(f"First 100 bytes hex: {pkt[:100].hex()}")
        else:
            print("No response")
    else:
        print(f"Invalid kex_len={kex_len}")
else:
    print("No KEXINIT from server")

s.close()