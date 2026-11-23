#!/usr/bin/env python3
"""Capture and fully parse server KEXINIT."""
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

def read_string(buf, pos):
    if pos + 4 > len(buf):
        return None, pos
    length = struct.unpack('>I', buf[pos:pos+4])[0]
    pos += 4
    if pos + length > len(buf):
        return None, pos
    result = buf[pos:pos+length].decode('ascii', errors='replace')
    pos += length
    return result, pos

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
]) + bytes(16) + bytes([0, 0, 0, 31, 115, 115, 104, 45, 101, 100, 50, 53, 53, 49, 57, 44, 101, 99, 100, 115, 97, 45, 115, 104, 97, 50, 45, 110, 110, 115, 116, 112, 53, 50, 49,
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
pkt = read_packet(s)
if pkt:
    print(f"Server KEXINIT len={len(pkt)}")
    buf = pkt[4:]  # Skip packet length
    
    # Parse message type
    msg_type = buf[0]
    print(f"Message type: {msg_type}")
    
    # Parse cookie
    cookie = buf[1:17]
    print(f"Cookie: {cookie.hex()}")
    
    # Parse kex_algorithms
    kex_len, pos = struct.unpack('>I', buf[17:21])[0], 21
    print(f"KEX alg length: {kex_len}")
    if 0 < kex_len < 500:
        kex_algs = buf[pos:pos+kex_len].decode('ascii', errors='replace')
        print(f"KEX alg: {kex_algs}")
        print(f"Has kex-strict-s-v00: {'kex-strict-s-v00' in kex_algs}")
        
        # Continue parsing other fields
        pos += kex_len
        
        # host_key_algorithms
        hk_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        hk_algs = buf[pos:pos+hk_len].decode('ascii', errors='replace')
        print(f"Host key alg: {hk_algs}")
        pos += hk_len
        
        # encC2s
        enc_c2s_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        enc_c2s = buf[pos:pos+enc_c2s_len].decode('ascii', errors='replace')
        print(f"encC2s: {enc_c2s}")
        pos += enc_c2s_len
        
        # encS2c
        enc_s2c_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        enc_s2c = buf[pos:pos+enc_s2c_len].decode('ascii', errors='replace')
        print(f"encS2c: {enc_s2c}")
        pos += enc_s2c_len
        
        # macC2s
        mac_c2s_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        mac_c2s = buf[pos:pos+mac_c2s_len].decode('ascii', errors='replace')
        print(f"macC2s: {mac_c2s}")
        pos += mac_c2s_len
        
        # macS2c
        mac_s2c_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        mac_s2c = buf[pos:pos+mac_s2c_len].decode('ascii', errors='replace')
        print(f"macS2c: {mac_s2c}")
        pos += mac_s2c_len
        
        # compC2s
        comp_c2s_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        comp_c2s = buf[pos:pos+comp_c2s_len].decode('ascii', errors='replace')
        print(f"compC2s: {comp_c2s}")
        pos += comp_c2s_len
        
        # compS2c
        comp_s2c_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        comp_s2c = buf[pos:pos+comp_s2c_len].decode('ascii', errors='replace')
        print(f"compS2c: {comp_s2c}")
        pos += comp_s2c_len
        
        # langC2s
        lang_c2s_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        lang_c2s = buf[pos:pos+lang_c2s_len].decode('ascii', errors='replace')
        print(f"langC2s: {lang_c2s}")
        pos += lang_c2s_len
        
        # langS2c
        lang_s2c_len, pos = struct.unpack('>I', buf[pos:pos+4])[0], pos+4
        lang_s2c = buf[pos:pos+lang_s2c_len].decode('ascii', errors='replace')
        print(f"langS2c: {lang_s2c}")
        pos += lang_s2c_len
        
        # first_kex_follows
        first_follows = buf[pos]
        print(f"first_kex_follows: {first_follows}")
        pos += 1
        
        # reserved
        reserved = buf[pos:pos+4]
        print(f"reserved: {reserved.hex()}")
        pos += 4
        
        print(f"\nTotal parsed: {pos} bytes")
        print(f"Packet length: {len(pkt)-4} bytes")
    else:
        print(f"Invalid kex_len={kex_len}")
        print(f"Raw bytes at pos 21: {buf[21:21+50].hex()}")
else:
    print("No KEXINIT from server")

s.close()