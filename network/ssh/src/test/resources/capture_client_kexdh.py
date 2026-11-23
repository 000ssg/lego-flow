#!/usr/bin/env python3
"""Capture KEXDH_INIT from standard SSH client."""
import subprocess
import socket
import struct
import os

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len = ord(sock.recv(1))
    total = pkt_len + 1
    payload = b''
    while len(payload) < total:
        data = sock.recv(total - len(payload))
        if not data:
            return None
        payload += data
    return payload

def parse_kexdh_init(data):
    """Parse KEXDH_INIT message."""
    pos = 0
    msg_type = data[pos]
    pos += 1
    
    # curve_name (string)
    curve_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    curve_name = data[pos:pos+curve_len].decode('utf-8')
    pos += curve_len
    
    # client_pub_key (mpint)
    key_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    client_pub_key = data[pos:pos+key_len]
    
    return {
        'msg_type': msg_type,
        'curve_name': curve_name,
        'client_pub_key_len': key_len,
        'client_pub_key_hex': client_pub_key.hex(),
        'total_len': len(data)
    }

# Connect and capture
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))

# Read version
version_c = sock.recv(256).decode('utf-8', errors='replace').strip()
print(f"Server version: {version_c}")
sock.sendall(b"SSH-2.0-LegoFlow-Test\r\n")
version_s = sock.recv(256).decode('utf-8', errors='replace').strip()
print(f"Client version: {version_s}")

# Read KEXINIT
kexinit = read_packet(sock)
if kexinit:
    print(f"KEXINIT received: {len(kexinit)} bytes")
    
    # Build our KEXINIT
    cookie = bytes(range(16))
    kex_list = b'ecdh-sha2-nistp256,curve25519-sha256'
    key_list = b'ssh-ed25519'
    enc_c2s = b'aes128-gcm@openssh.com'
    enc_s2c = b'aes128-gcm@openssh.com'
    mac_c2s = b'<none>'
    mac_s2c = b'<none>'
    comp_c2s = b'none'
    comp_s2c = b'none'
    lang_c2s = b''
    lang_s2c = b''
    first = 0
    
    buf = bytearray()
    buf += bytes([20])  # msg type
    buf += bytes(cookie)
    
    def write_string(data):
        buf += struct.pack('>I', len(data))
        buf += data
    
    write_string(kex_list)
    write_string(key_list)
    write_string(enc_c2s)
    write_string(enc_s2c)
    write_string(mac_c2s)
    write_string(mac_s2c)
    write_string(comp_c2s)
    write_string(comp_s2c)
    write_string(lang_c2s)
    write_string(lang_s2c)
    buf += struct.pack('>I', first)
    
    # Pad to multiple of 8 (packet_length + 4 must be multiple of 8)
    pkt_len = len(buf)
    pad = (8 - (pkt_len % 8)) % 8
    if pad < 4:
        pad += 8
    buf += os.urandom(pad)
    
    # Send KEXINIT
    pkt = struct.pack('>I', len(buf)) + bytes([pad]) + bytes(buf)
    sock.sendall(pkt)
    sock.flush()
    print(f"KEXINIT sent: {len(pkt)} bytes")
    
    # Read KEXDH_INIT
    kexdh = read_packet(sock)
    if kexdh:
        parsed = parse_kexdh_init(kexdh)
        print(f"KEXDH_INIT: {parsed}")
        print(f"KEXDH_INIT hex: {kexdh.hex()}")
    else:
        print("No KEXDH_INIT received")
else:
    print("No KEXINIT received")

sock.close()
