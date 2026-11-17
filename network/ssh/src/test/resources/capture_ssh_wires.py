#!/usr/bin/env python3
"""
Capture exact wire bytes from reference SSH client by intercepting the socket.
"""
import socket
import struct
import threading
import subprocess
import os
import sys

# Store captured packets
captured_packets = []

def parse_ssh_packet(data):
    """Parse SSH packet and return message type and payload"""
    if len(data) < 5:
        return None, None
    
    pkt_len = struct.unpack('>I', data[:4])[0]
    padding_len = data[4]
    payload = data[5:5+pkt_len]
    msg_type = payload[0]
    
    return msg_type, payload

def tcpdump_ssh_port(host, port, duration=5):
    """Use tcpdump to capture SSH packets"""
    import subprocess
    cmd = ['tcpdump', '-i', 'lo', '-w', '/tmp/ssh_capture.pcap', 
           '-s', '0', f'tcp port {port}', '-a', f'duration:{duration}']
    subprocess.run(cmd, timeout=duration+5)

def capture_with_tcpdump():
    """Capture using tcpdump"""
    print("Starting tcpdump capture...")
    tcpdump_ssh_port('127.0.0.1', 2222, duration=10)
    
    # Parse pcap
    print("\nParsing pcap file...")
    packets = []
    with open('/tmp/ssh_capture.pcap', 'rb') as f:
        # Skip pcap global header
        f.read(24)
        
        while True:
            header = f.read(16)
            if len(header) < 16:
                break
            
            ts_sec, ts_usec, incl_len, orig_len = struct.unpack('<IIII', header)
            data = f.read(incl_len)
            
            # Parse IP packet
            if len(data) < 20:
                continue
            
            # Check if TCP
            if data[9] != 6:  # Not TCP
                continue
            
            # Parse TCP
            tcp_offset = data[9] * 4
            src_port = struct.unpack('>H', data[12:14])[0]
            dst_port = struct.unpack('>H', data[14:16])[0]
            seq_num = struct.unpack('>I', data[16:20])[0]
            ack_num = struct.unpack('>I', data[20:24])[0]
            data_offset = (data[32] >> 4) * 4
            
            # Check if SSH port
            if src_port != 2222 and dst_port != 2222:
                continue
            
            # Extract TCP payload
            payload_start = 20 + data_offset
            payload = data[payload_start:payload_start + incl_len - payload_start]
            
            if len(payload) > 0:
                packets.append({
                    'src_port': src_port,
                    'dst_port': dst_port,
                    'payload': payload,
                    'len': len(payload)
                })
    
    # Print SSH packets
    print(f"\nCaptured {len(packets)} TCP packets")
    for i, pkt in enumerate(packets[:20]):
        print(f"\nPacket {i+1}: {pkt['len']} bytes from port {pkt['src_port']}")
        print(f"  Hex: {pkt['payload'][:50].hex()}...")
        
        # Try to parse as SSH packet
        msg_type, payload = parse_ssh_packet(pkt['payload'])
        if msg_type is not None:
            msg_names = {
                20: 'KEXINIT',
                30: 'KEX_ECDH_INIT',
                31: 'KEX_ECDH_REPLY',
                21: 'NEWKEYS'
            }
            print(f"  SSH Message: {msg_names.get(msg_type, f'UNKNOWN({msg_type})')}")

if __name__ == '__main__':
    # Run SSH client while capturing
    print("Starting SSH client...")
    proc = subprocess.Popen([
        'ssh', '-o', 'StrictHostKeyChecking=no',
        '-o', 'UserKnownHostsFile=/dev/null',
        '-o', 'KexAlgorithms=curve25519-sha256',
        '-p', '2222',
        'legoflow@localhost', 'echo test'
    ], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    
    # Start tcpdump in background
    tcpdump_thread = threading.Thread(target=tcpdump_ssh_port, args=('127.0.0.1', 2222, 10))
    tcpdump_thread.start()
    
    # Wait for SSH to complete
    proc.wait(timeout=15)
    tcpdump_thread.join(timeout=15)
    
    print(f"SSH exited with code: {proc.returncode}")
    
    # Parse captured packets
    capture_with_tcpdump()
