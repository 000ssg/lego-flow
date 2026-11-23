#!/usr/bin/env python3
"""Capture exact KEXDH_INIT from standard SSH client using tcpdump."""
import subprocess
import socket
import struct
import time
import os

def read_packet(sock):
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

# Start tcpdump to capture traffic
subprocess.run(['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_test.pcap', 'port 2222'], 
               capture_output=True, timeout=1)

# Connect and capture
sock = socket.create_connection(('localhost', 2222), timeout=5)
sock.settimeout(2)

# Read server version
banner = b''
while b'\n' not in banner:
    banner += sock.recv(1)
print(f"Server banner: {banner.decode().strip()}")

# Read server KEXINIT
kexinit = read_packet(sock)
print(f"Server KEXINIT: {len(kexinit)} bytes")
print(f"  Type: {kexinit[0]}")

# Check for kex-strict-s-v00
kex_algs_len = struct.unpack('>I', kexinit[17:21])[0]
kex_algs = kexinit[21:21+kex_algs_len].decode('ascii', errors='replace')
print(f"  KEX alg length: {kex_algs_len}")
print(f"  Server KEX alg start: {kex_algs[:100]}...")
if 'kex-strict-s-v00' in kex_algs:
    print(f"  Server advertises kex-strict-s-v00@openssh.com")

# Read standard SSH's KEXINIT by running ssh command
print("\n=== Running standard SSH to capture its KEXDH_INIT ===")
result = subprocess.run(['ssh', '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes', 
                         '-p', '2222', 'legoflow@localhost', 'echo', 'test'],
                        capture_output=True, timeout=10)
print(f"SSH exit code: {result.returncode}")

# Wait for tcpdump to finish
time.sleep(1)
os.kill(os.getpid(), 15)  # Kill tcpdump

# Parse the pcap
print("\n=== Parsing pcap ===")
result = subprocess.run(['tcpdump', '-r', '/tmp/ssh_test.pcap', '-X'], 
                        capture_output=True, text=True, timeout=5)
lines = result.stdout.split('\n')

# Find KEXDH_INIT packets (type 30)
for i, line in enumerate(lines):
    if '1e 00 00 00' in line or '0x0000' in line:
        # Check if this is KEXDH_INIT (type 30 = 0x1e)
        if i > 0 and '1e 00 00 00' in lines[i-1]:
            print(f"Found KEXDH_INIT at line {i}")
            # Print next few lines
            for j in range(i-1, min(i+10, len(lines))):
                print(lines[j])

os.remove('/tmp/ssh_test.pcap')
print("\n=== Done ===")
