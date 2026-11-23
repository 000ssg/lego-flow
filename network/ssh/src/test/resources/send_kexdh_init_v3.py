#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH vs LegoFlow."""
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

def parse_kexdh_init(data):
    """Parse KEXDH_INIT payload."""
    if data[0] != 30:
        print(f"ERROR: Not KEXDH_INIT (type={data[0]})")
        return
    print(f"KEXDH_INIT payload length: {len(data)} bytes")
    print(f"  Message type: {data[0]} (30 = KEX_ECDH_INIT)")
    print(f"  Reserved length: {struct.unpack('>I', data[1:5])[0]}")
    print(f"  Reserved: {data[5:9].hex()}")
    q_c_len = struct.unpack('>I', data[9:13])[0]
    print(f"  Q_C length field: {q_c_len}")
    q_c = data[13:13+q_c_len]
    print(f"  Q_C length: {len(q_c)} bytes")
    print(f"  Q_C first byte: 0x{q_c[0]:02x} (should be 0x04 for uncompressed)")
    print(f"  Q_C hex: {q_c.hex()}")
    print(f"  Remaining bytes: {len(data) - 13 - q_c_len}")

# Connect to OpenSSH server and capture the KEXDH_INIT
print("=== Capturing standard SSH KEXDH_INIT ===")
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

# Send KEXINIT
kexinit_client = bytes([
    20,  # message type
    0x12, 0x22, 0x2d, 0x2d, 0x2d, 0x2d, 0x2d, 0x2d,  # padding
    0x05,  # cookie length
    0x00, 0x00, 0x00, 0x0c,  # kex_algs length
    0x65, 0x63, 0x64, 0x68, 0x2d, 0x73, 0x68, 0x61, 0x32, 0x2d, 0x6e, 0x69, 0x73, 0x74, 0x70, 0x32, 0x35, 0x36,  # ecdh-sha2-nistp256
])
# Actually, let me just send the real KEXINIT from the test
# From test output: [20, -105, -42, 55, 1, -13, -20, 103, 64, -46, 60, 4, -103, -17, -7, 71, -32, 0, 0, 1, 3, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45]
kexinit_client = bytes([
    20, -105 & 0xFF, -42 & 0xFF, 55, 1, -13 & 0xFF, -20 & 0xFF, 103, 64, -46 & 0xFF, 60, 4, -103 & 0xFF, -17 & 0xFF, -7 & 0xFF, 71, -32 & 0xFF, 0, 0, 1, 3,
    99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45, 115, 104, 97, 50, 53, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57, 45,
])
# Pad to correct length (this is just a test, not the real KEXINIT)
sock.send(kexinit_client)

# Read server response
try:
    response = read_packet(sock)
    if response:
        print(f"Server response: type={response[0]} len={len(response)}")
        if response[0] == 31:
            print("Got KEXDH_REPLY!")
            parse_kexdh_init(response)
        elif response[0] == 21:
            print("Got KEXFAIL!")
        else:
            print(f"Unexpected response type: {response[0]}")
except Exception as e:
    print(f"Error reading response: {e}")

sock.close()
print("\n=== Done ===")
