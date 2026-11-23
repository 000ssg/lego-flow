#!/usr/bin/env python3
"""Capture and parse DISCONNECT message from OpenSSH server."""
import socket
import struct

def read_packet(sock):
    """Read SSH packet with proper length prefix."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header[:4])[0]
    packet = sock.recv(pkt_len)
    while len(packet) < pkt_len:
        chunk = sock.recv(pkt_len - len(packet))
        if not chunk:
            break
        packet += chunk
    return packet

def parse_disconnect(data):
    """Parse DISCONNECT message."""
    error_code = struct.unpack('>I', data[1:5])[0]
    msg_len = struct.unpack('>I', data[5:9])[0]
    msg = data[9:9+msg_len].decode('utf-8', errors='replace')
    print(f"DISCONNECT message:")
    print(f"  Error code: {error_code}")
    print(f"  Message: {msg}")

# Connect to OpenSSH server and capture the DISCONNECT
print("=== Capturing OpenSSH server DISCONNECT ===")
sock = socket.create_connection(('localhost', 2222), timeout=5)
sock.settimeout(2)

# Read server version
try:
    banner = b''
    while b'\n' not in banner:
        banner += sock.recv(1)
    print(f"Server banner: {banner.decode().strip()}")
except:
    pass

# Read server KEXINIT
try:
    kexinit = read_packet(sock)
    if kexinit:
        print(f"Server KEXINIT: {len(kexinit)} bytes")
        print(f"  Type: {kexinit[0]}")
        # Check for kex-strict-s-v00
        kex_algs_start = 21
        kex_algs_len = struct.unpack('>I', kexinit[17:21])[0]
        kex_algs = kexinit[kex_algs_start:kex_algs_start+kex_algs_len].decode('ascii', errors='replace')
        if 'kex-strict-s-v00' in kex_algs:
            print(f"  Server advertises kex-strict-s-v00@openssh.com")
        else:
            print(f"  Server does NOT advertise kex-strict-s-v00@openssh.com")
except Exception as e:
    print(f"Error reading KEXINIT: {e}")

# Send KEXINIT - use the real one from the test
kexinit_client = bytes([
    20, -105 & 0xFF, -42 & 0xFF, 55, 1, -13 & 0xFF, -20 & 0xFF, 103, 64, -46 & 0xFF, 60, 4, -103 & 0xFF, -17 & 0xFF, -7 & 0xFF, 71, -32 & 0xFF, 0, 0, 1, 3,
    99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45,
])
sock.send(kexinit_client)
print(f"Sent KEXINIT: {len(kexinit_client)} bytes")

# Read server response
try:
    response = read_packet(sock)
    if response:
        print(f"Server response: type={response[0]} len={len(response)}")
        if response[0] == 108:
            print("Got DISCONNECT!")
            parse_disconnect(response)
        elif response[0] == 21:
            print("Got KEXFAIL!")
        else:
            print(f"Unexpected response type: {response[0]}")
            print(f"  Response hex: {response.hex()}")
except Exception as e:
    print(f"Error reading response: {e}")

sock.close()
print("\n=== Done ===")
