#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH vs LegoFlow."""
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

def parse_kexdh_init(data, label):
    print(f"\n=== {label} ===")
    print(f"Total length: {len(data)} bytes")
    if data[0] == 30:
        print(f"  Message type: 30 (KEX_ECDH_INIT)")
        reserved_len = struct.unpack('>I', data[1:5])[0]
        print(f"  Reserved length: {reserved_len}")
        reserved = data[5:9]
        print(f"  Reserved: {reserved.hex()}")
        q_c_len = struct.unpack('>I', data[9:13])[0]
        print(f"  Q_C length field: {q_c_len}")
        q_c = data[13:13+q_c_len]
        print(f"  Q_C length: {len(q_c)} bytes")
        print(f"  Q_C first byte: 0x{q_c[0]:02x}")
        print(f"  Q_C hex: {q_c.hex()}")
        remaining = len(data) - 13 - q_c_len
        print(f"  Remaining bytes: {remaining}")
        if remaining > 0:
            print(f"  WARNING: Extra bytes after Q_C!")
    else:
        print(f"  Message type: {data[0]} (expected 30)")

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

# Find KEXDH_INIT packets
kexdh_inits = []
for i, line in enumerate(lines):
    if '1e 00 00 00' in line:
        # Collect the hex dump
        hex_lines = []
        for j in range(i, min(i+5, len(lines))):
            hex_lines.append(lines[j])
        kexdh_inits.append('\n'.join(hex_lines))

print(f"Found {len(kexdh_inits)} KEXDH_INIT packets")
for i, init in enumerate(kexdh_inits):
    print(f"\nPacket {i+1}:")
    print(init)

os.remove('/tmp/ssh_compare.pcap')
print("\n=== Done ===")
