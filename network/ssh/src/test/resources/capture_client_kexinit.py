#!/usr/bin/env python3
"""Capture KEXINIT from standard SSH client."""
import subprocess
import socket
import struct
import time
import os

def read_packet(sock):
    """Read SSH packet with proper length prefix."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    if pkt_len == 0:
        return None
    data = sock.recv(pkt_len)
    while len(data) < pkt_len:
        chunk = sock.recv(pkt_len - len(data))
        if not chunk:
            return None
        data += chunk
    return data

def parse_kexinit(data):
    """Parse KEXINIT to extract kex_algorithms."""
    if data[0] != 20:
        return None
    pos = 17  # skip message type + cookie
    kex_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    kex_str = data[pos:pos+kex_len].decode('utf-8', errors='replace')
    return kex_str

# Start tcpdump to capture packets
import subprocess
tcpdump_proc = subprocess.Popen(
    ['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_client.pcap', 'port 2222'],
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE
)
time.sleep(0.5)

# Run SSH client
result = subprocess.run(
    ['ssh', '-o', 'StrictHostKeyChecking=no', '-o', 'BatchMode=yes',
     '-p', '2222', 'legoflow@localhost', 'echo', 'test'],
    capture_output=True,
    text=True
)
print(f"SSH exit code: {result.returncode}")

# Wait for tcpdump to finish
time.sleep(0.5)
tcpdump_proc.terminate()
tcpdump_proc.wait()

# Parse pcap
try:
    from scapy.all import rdpcap, TCP
    packets = rdpcap('/tmp/ssh_client.pcap')
    
    # Find SSH packets
    ssh_data = b''
    for pkt in packets:
        if TCP in pkt:
            if pkt[TCP].dport == 2222 or pkt[TCP].sport == 2222:
                payload = bytes(pkt[TCP].payload)
                if payload:
                    ssh_data += payload
    
    print(f"\nCaptured SSH data: {len(ssh_data)} bytes")
    
    # Parse packets
    pos = 0
    while pos < len(ssh_data):
        if pos + 4 > len(ssh_data):
            break
        pkt_len = struct.unpack('>I', ssh_data[pos:pos+4])[0]
        if pkt_len == 0 or pkt_len > 10000:
            break
        pkt_data = ssh_data[pos+4:pos+4+pkt_len]
        pos += 4 + pkt_len
        
        if len(pkt_data) > 0 and pkt_data[0] == 20:  # KEXINIT
            kex_str = parse_kexinit(pkt_data)
            if kex_str:
                print(f"\nKEXINIT found:")
                print(f"  Length: {len(pkt_data)}")
                print(f"  KEX alg length: {kex_str.count(',') + 1} algorithms")
                print(f"  Contains kex-strict: {'kex-strict' in kex_str}")
                if 'kex-strict' in kex_str:
                    print(f"  Full kex_algorithms: {kex_str}")
except Exception as e:
    print(f"Error parsing pcap: {e}")
    print("Try installing scapy: pip install scapy")

# Cleanup
try:
    os.remove('/tmp/ssh_client.pcap')
except:
    pass
