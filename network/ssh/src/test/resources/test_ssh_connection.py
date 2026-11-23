#!/usr/bin/env python3
"""Test SSH connection to investigate server behavior."""
import socket
import struct

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len = ord(sock.recv(1))
    payload_len = pkt_len - pad_len - 1
    payload = sock.recv(payload_len)
    if len(payload) < payload_len:
        return None
    padding = sock.recv(pad_len)
    return payload

def write_packet(sock, payload):
    """Write SSH packet."""
    pad_len = 16 - ((len(payload) + 5) % 8)
    if pad_len < 4:
        pad_len += 8
    pkt_len = 1 + len(payload) + pad_len
    packet = struct.pack('>I', pkt_len) + struct.pack('B', pad_len) + payload
    import os
    packet += os.urandom(pad_len)
    sock.sendall(packet)

# Connect to server
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))
sock.settimeout(5)

# Read server version
version = b''
while b'\n' not in version:
    version += sock.recv(1)
print('Server version:', version.strip())

# Send client version
sock.sendall(b'SSH-2.0-test\r\n')

# Read server KEXINIT
kexinit = read_packet(sock)
if kexinit:
    print(f'Server KEXINIT: {len(kexinit)} bytes')
    print(f'First 50 bytes: {kexinit[:50]}')
    
    # Parse kex_algorithms (msg_type=1, cookie=16, then kex_algorithms)
    pos = 17  # 1 byte msg type + 16 bytes cookie
    kex_len = struct.unpack('>I', kexinit[pos:pos+4])[0]
    print(f'kex_algorithms length: {kex_len}')
    kex_algs = kexinit[pos+4:pos+4+kex_len].decode('utf-8', errors='replace')
    print(f'kex_algorithms: {kex_algs}')
    
    # Check for kex-strict
    has_strict = 'kex-strict-s-v00@openssh.com' in kex_algs
    print(f'Has kex-strict-s: {has_strict}')
    
    # Send our KEXINIT (without kex-strict)
    cookie = b'\x00' * 16
    our_kex = b'ecdh-sha2-nistp256,curve25519-sha256'
    our_hostkeys = b'ssh-ed25519'
    our_ciphers = b'aes128-gcm@openssh.com'
    our_macs = b'hmac-sha2-256'
    
    our_kex_init = struct.pack('>B', 20) + cookie
    our_kex_init += struct.pack('>I', len(our_kex)) + our_kex
    our_kex_init += struct.pack('>I', len(our_hostkeys)) + our_hostkeys
    our_kex_init += struct.pack('>I', len(our_ciphers)) + our_ciphers
    our_kex_init += struct.pack('>I', len(our_ciphers)) + our_ciphers  # server cipher
    our_kex_init += struct.pack('>I', len(our_macs)) + our_macs
    our_kex_init += struct.pack('>I', len(our_macs)) + our_macs  # server mac
    our_kex_init += struct.pack('>I', len(b'none')) + b'none'
    our_kex_init += struct.pack('>I', len(b'none')) + b'none'
    our_kex_init += struct.pack('>I', 0)  # lang
    our_kex_init += struct.pack('>I', 0)  # sig
    our_kex_init += struct.pack('B', 0)  # firstKexPacketFollows
    
    write_packet(sock, our_kex_init)
    print(f'Sent KEXINIT: {len(our_kex_init)} bytes')
    
    # Wait for server response
    import time
    time.sleep(1)
    
    # Try to read next packet
    header = sock.recv(4)
    if header:
        pkt_len = struct.unpack('>I', header)[0]
        print(f'Server sent packet: len={pkt_len}')
        # Read the packet
        pad_len = ord(sock.recv(1))
        payload_len = pkt_len - pad_len - 1
        payload = sock.recv(payload_len)
        print(f'Packet type: {payload[0] if payload else "empty"}')
    else:
        print('Server closed connection!')
else:
    print('No KEXINIT received')

sock.close()