#!/usr/bin/env python3
"""
Capture exact wire bytes from reference SSH client and our implementation.
"""
import socket
import struct
import subprocess
import sys

def read_line(sock):
    data = b''
    while b'\n' not in data:
        chunk = sock.recv(1)
        if not chunk:
            break
        data += chunk
    return data.decode('utf-8', errors='replace').strip()

def read_packet(sock):
    len_bytes = sock.recv(4)
    if len(len_bytes) != 4:
        return None
    pkt_len = struct.unpack('>I', len_bytes)[0]
    payload = b''
    while len(payload) < pkt_len:
        chunk = sock.recv(pkt_len - len(payload))
        if not chunk:
            break
        payload += chunk
    return payload

def send_packet(sock, payload):
    pkt_len = len(payload)
    padding_len = (8 - ((1 + pkt_len) % 8)) % 8
    total_len = 1 + pkt_len + padding_len
    packet = struct.pack('>I', total_len)
    packet += struct.pack('B', padding_len)
    packet += payload
    # Random padding
    import os
    packet += os.urandom(padding_len)
    sock.sendall(packet)

def capture_reference_ssh():
    """Capture reference SSH client behavior"""
    print("=== REFERENCE SSH CLIENT ===")
    
    # Run ssh with verbose output
    result = subprocess.run([
        'ssh', '-v',
        '-o', 'StrictHostKeyChecking=no',
        '-o', 'UserKnownHostsFile=/dev/null',
        '-o', 'KexAlgorithms=curve25519-sha256',
        '-p', '2222',
        'legoflow@localhost', 'echo test'
    ], capture_output=True, text=True, timeout=10)
    
    # Parse verbose output
    for line in result.stderr.split('\n'):
        if 'KEX' in line or 'kex:' in line or 'MSG_' in line:
            print(f"[REF] {line.strip()}")
    
    print(f"[REF] Exit code: {result.returncode}")
    return result.returncode

def capture_our_implementation():
    """Capture our SSH client behavior"""
    print("\n=== OUR SSH IMPLEMENTATION ===")
    
    # This will be implemented in Java test
    # For now, just print placeholder
    print("[OUR] To be implemented in Java test")
    return None

if __name__ == '__main__':
    capture_reference_ssh()
    capture_our_implementation()
