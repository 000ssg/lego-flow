#!/usr/bin/env python3
"""Capture and fully parse server KEXINIT with proper packet reading."""
import socket
import struct

def read_ssh_packet(sock):
    """Read SSH packet with proper length prefix."""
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

def parse_kexinit(pkt):
    """Parse KEXINIT packet and return all fields."""
    buf = pkt[4:]  # Skip packet length
    pos = 0
    
    # Message type
    msg_type = buf[pos]
    pos += 1
    print(f"Message type: {msg_type}")
    
    # Cookie
    cookie = buf[pos:pos+16]
    pos += 16
    print(f"Cookie: {cookie.hex()}")
    
    def read_name_list(buf, pos):
        length = struct.unpack('>I', buf[pos:pos+4])[0]
        pos += 4
        if length == 0:
            return [], pos
        names = buf[pos:pos+length].decode('ascii', errors='replace').split(',')
        pos += length
        return names, pos
    
    # Parse each field
    fields = {}
    
    fields['kex'], pos = read_name_list(buf, pos)
    fields['host_key'], pos = read_name_list(buf, pos)
    fields['enc_c2s'], pos = read_name_list(buf, pos)
    fields['enc_s2c'], pos = read_name_list(buf, pos)
    fields['mac_c2s'], pos = read_name_list(buf, pos)
    fields['mac_s2c'], pos = read_name_list(buf, pos)
    fields['comp_c2s'], pos = read_name_list(buf, pos)
    fields['comp_s2c'], pos = read_name_list(buf, pos)
    fields['lang_c2s'], pos = read_name_list(buf, pos)
    fields['lang_s2c'], pos = read_name_list(buf, pos)
    
    # first_kex_follows
    first_follows = buf[pos]
    pos += 1
    fields['first_kex_follows'] = first_follows
    
    # reserved
    reserved = buf[pos:pos+4]
    pos += 4
    fields['reserved'] = reserved.hex()
    
    return fields

# Connect and read version
s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
version = b''
while b'\n' not in version:
    version += s.recv(1)
print(f"Server version: {version.strip().decode()}")

# Send KEXINIT with minimal algorithms
my_kexinit = bytes([
    20,  # message type
]) + bytes(16) + bytes([0, 0, 0, 31, 115, 115, 104, 45, 101, 100, 50, 53, 53, 49, 57, 44, 101, 99, 100, 115, 97, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 53, 50, 49,
    0, 0, 0, 52, 97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
    0, 0, 0, 52, 97, 101, 115, 49, 50, 56, 45, 103, 99, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 99, 104, 97, 99, 104, 97, 50, 48, 45, 112, 111, 108, 121, 49, 51, 48, 53, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109,
    0, 0, 0, 43, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54,
    0, 0, 0, 43, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54, 45, 101, 116, 109, 64, 111, 112, 101, 110, 115, 115, 104, 46, 99, 111, 109, 44, 104, 109, 97, 99, 45, 115, 104, 97, 50, 45, 50, 53, 54,
    0, 0, 0, 4, 110, 111, 110, 101,
    0, 0, 0, 4, 110, 111, 110, 101,
    0, 0, 0, 0,
    0, 0, 0, 0,
    0,  # first_kex_follows
    0, 0, 0, 0,  # reserved
])

pkt_len = len(my_kexinit) - 4
pad_len = (8 - (1 + pkt_len) % 8) % 8
if pad_len < 4:
    pad_len += 8
full_packet = struct.pack('>I', len(my_kexinit)) + bytes([pad_len]) + my_kexinit + bytes(pad_len)
s.sendall(full_packet)
print(f"Sent KEXINIT, len={len(full_packet)}")

# Read server KEXINIT
pkt = read_ssh_packet(s)
if pkt:
    print(f"Server KEXINIT len={len(pkt)}")
    fields = parse_kexinit(pkt)
    
    print(f"\n=== KEX Algorithms ===")
    for alg in fields['kex']:
        print(f"  {alg}")
    
    print(f"\n=== Host Key Algorithms ===")
    for alg in fields['host_key']:
        print(f"  {alg}")
    
    print(f"\n=== Enc C2S ===")
    for alg in fields['enc_c2s']:
        print(f"  {alg}")
    
    print(f"\n=== Enc S2C ===")
    for alg in fields['enc_s2c']:
        print(f"  {alg}")
    
    print(f"\n=== MAC C2S ===")
    for alg in fields['mac_c2s']:
        print(f"  {alg}")
    
    print(f"\n=== MAC S2C ===")
    for alg in fields['mac_s2c']:
        print(f"  {alg}")
    
    print(f"\n=== First KEX Follows ===")
    print(f"  {fields['first_kex_follows']}")
    
    print(f"\n=== Check for kex-strict-s-v00 ===")
    if 'kex-strict-s-v00@openssh.com' in fields['kex']:
        print("  FOUND kex-strict-s-v00@openssh.com")
    else:
        print("  NOT FOUND kex-strict-s-v00@openssh.com")
else:
    print("No KEXINIT from server")

s.close()