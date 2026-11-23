#!/usr/bin/env python3
"""Capture and compare KEXINIT from standard SSH vs LegoFlow."""
import socket
import struct
import subprocess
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

def parse_kexinit(data, label):
    print(f"\n=== {label} ===")
    print(f"Total length: {len(data)} bytes")
    if data[0] == 20:
        print(f"  Message type: 20 (KEXINIT)")
        cookie = data[1:17]
        print(f"  Cookie: {cookie.hex()}")
        kex_len = struct.unpack('>I', data[17:21])[0]
        print(f"  KEX alg length: {kex_len}")
        kex_algs = data[21:21+kex_len]
        print(f"  KEX alg start (first 50 bytes): {kex_algs[:50].decode('ascii', errors='replace')}")
        if b'kex-strict-c-v00' in kex_algs:
            print(f"  FOUND kex-strict-c-v00@openssh.com")
        else:
            print(f"  kex-strict-c-v00@openssh.com NOT found")
        if b'kex-strict-s-v00' in kex_algs:
            print(f"  FOUND kex-strict-s-v00@openssh.com")
        else:
            print(f"  kex-strict-s-v00@openssh.com NOT found")
    else:
        print(f"  Message type: {data[0]} (expected 20)")

# Start tcpdump
print("Starting tcpdump...")
tcpdump_proc = subprocess.Popen(['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_compare.pcap', 'port 2222'],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE)
time.sleep(0.5)

# Run standard SSH
print("\n=== Running standard SSH ===")
result = subprocess.run(['ssh', '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes',
                         '-p', '2222', 'legoflow@localhost', 'echo', 'test'],
                        capture_output=True, timeout=10)
print(f"SSH exit code: {result.returncode}")

time.sleep(0.5)
tcpdump_proc.terminate()
tcpdump_proc.wait()

# Parse pcap
print("\n=== Parsing pcap ===")
result = subprocess.run(['tcpdump', '-r', '/tmp/ssh_compare.pcap', '-X'],
                        capture_output=True, text=True, timeout=5)
lines = result.stdout.split('\n')

# Find KEXINIT packets (type 20 = 0x14)
kexinits = []
for i, line in enumerate(lines):
    if '14 00 00 00' in line or (line.strip().startswith('0x') and '14' in line.split()[1:3]):
        # Collect the hex dump
        hex_lines = []
        for j in range(i, min(i+10, len(lines))):
            hex_lines.append(lines[j])
        kexinits.append('\n'.join(hex_lines))

print(f"Found {len(kexinits)} KEXINIT packets")
for i, init in enumerate(kexinits):
    print(f"\nPacket {i+1}:")
    print(init)

os.remove('/tmp/ssh_compare.pcap')
print("\n=== Done ===")
